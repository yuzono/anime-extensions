package eu.kanade.tachiyomi.animeextension.de.animetoast

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeToast :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/").useAsJsoup()
        val animes = document.select("div.row div.col-md-4 div.video-item div.item-thumbnail a[href]")
            .mapNotNull(::animeFromLink)
            .distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            addQueryParameter("s", query.trim())
            filters.firstInstanceOrNull<CategoryFilter>()?.toUriPart()?.let { addQueryParameter("category_name", it) }
            filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()?.let { addQueryParameter("tag", it) }
        }.build()
        val document = client.get(url).useAsJsoup()
        val animes = document.select("section.video-listing div.item-thumbnail a[href]")
            .mapNotNull(::animeFromLink)
            .distinctBy { it.url }
        return AnimesPage(animes, document.selectFirst(".wp-pagenavi .nextpostslink") != null)
    }

    override fun getFilterList() = getAnimeToastFilters()

    private fun animeFromLink(link: Element): SAnime? {
        val title = link.attr("title").ifEmpty { return null }
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            this.title = title
            thumbnail_url = link.selectFirst("img")?.absUrl("src")
        }
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetails(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeList(document, anime) else episodes,
        )
    }

    private fun animeDetails(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.selectFirst("div.item-content > p img")?.absUrl("src")
        genre = document.select("div.item-content a[rel=tag]").joinToString { it.text() }.ifEmpty { null }
        val categories = document.categories()
        status = when {
            "Airing" in categories -> SAnime.ONGOING
            "Upcoming" in categories -> SAnime.UNKNOWN
            else -> SAnime.COMPLETED
        }
        if ("Movie" in categories) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            document.selectFirst("div.item-content > p")?.text()
                ?.takeUnless { it.startsWith("Genre:") }
                ?.let(::append)
            document.selectFirst("div.item-content > p:contains(Season Start)")?.text()?.let {
                if (isNotEmpty()) append("\n\n")
                append(it)
            }
        }.ifEmpty { null }
    }

    private fun Document.categories() = select("div.item-content a[rel='category tag']").map { it.text() }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        val animes = document.select("div.item-content div.smart-box:has(h2:contains(Verbindungen)) div.item-thumbnail a[href]")
            .mapNotNull(::animeFromLink)
            .filter { it.url != anime.url }
            .distinctBy { it.url }
        return if (animes.isEmpty()) emptyList() else listOf(Related("Verbindungen", animes))
    }

    // ============================== Episodes ==============================
    private suspend fun episodeList(document: Document, anime: SAnime): List<SEpisode> {
        val links = document.select(EPISODE_LINK_SELECTOR).distinctBy { it.text().episodeKey() }
        if (links.isEmpty()) return emptyList()

        val categories = document.categories()
        if ("Serie" !in categories && links.size == 1) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    // Not the title: the app strips the anime's title from episode names.
                    name = if ("Movie" in categories) "Film" else links.first().text().ifEmpty { "Film" }
                    episode_number = 1F
                },
            )
        }

        // Long series list whole seasons ("S01:E01-61") that link to a page of their own, which
        // several seasons may share. Each such page is expanded once, at its first season.
        val rangeIndices = links.indices.filter { RANGE_REGEX.containsMatchIn(links[it].text()) }
        val seasonPages = rangeIndices.zip(rangeIndices.parallelMap { seasonPageUrl(links[it]) }).toMap()
        val expandedIndices = seasonPages.entries
            .filter { it.value != null }
            .distinctBy { it.value!!.encodedPath }
            .map { it.key }
        val seasonEpisodes = expandedIndices.zip(expandedIndices.parallelMap { seasonEpisodes(links[it], seasonPages[it]!!) }).toMap()

        // A season's episodes may also be listed one by one in another server tab ("E1073").
        return links.indices.flatMap { index ->
            seasonEpisodes[index]?.map { (if (it.episode_number >= 0F) it.episode_number.toString() else it.url) to it }
                ?: if (seasonPages[index] != null) emptyList() else listOf(links[index].text().episodeKey() to links[index].toEpisode())
        }.distinctBy { it.first }.map { it.second }.reversed()
    }

    private fun Element.toEpisode() = SEpisode.create().apply {
        setUrlWithoutDomain(absUrl("href"))
        val label = text()
        val key = label.episodeKey()
        val number = NUMBER_REGEX.find(key)?.value?.toFloatOrNull()
        name = if (number != null && NUMBER_REGEX.matches(key)) "Ep. ${key.removeSuffix(".0")}" else label
        number?.let { episode_number = it }
    }

    private suspend fun seasonPageUrl(link: Element) = client.get(link.absUrl("href")).useAsJsoup()
        .selectFirst("#player-embed a[href]")?.absUrl("href")?.toHttpUrlOrNull()
        ?.takeIf { it.host == baseUrl.toHttpUrl().host }

    private suspend fun seasonEpisodes(range: Element, pageUrl: HttpUrl): List<SEpisode> {
        val start = RANGE_REGEX.find(range.text())!!.groupValues[1].toFloat()
        val links = client.get(pageUrl).useAsJsoup().select(EPISODE_LINK_SELECTOR).distinctBy { it.text().episodeKey() }
        val firstNumber = links.firstNotNullOfOrNull { it.text().episodeKey().toFloatOrNull() } ?: 1F
        return links.map { link ->
            link.toEpisode().apply {
                val number = link.text().episodeKey().toFloatOrNull() ?: return@apply
                episode_number = start + number - firstNumber
                name = "Ep. ${episode_number.toString().removeSuffix(".0")}"
            }
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = (baseUrl + episode.url).toHttpUrl()
        val document = client.get(episodeUrl).useAsJsoup()
        val links = document.select(EPISODE_LINK_SELECTOR)
        val linkId = episodeUrl.queryParameter("link")
        val current = linkId?.let { id -> links.firstOrNull { it.absUrl("href").toHttpUrlOrNull()?.queryParameter("link") == id } }
            ?: links.firstOrNull { it.hasClass("current-link") }
            ?: links.firstOrNull()
            ?: return emptyList()
        val key = current.text().episodeKey()
        val selection = preferences.getStringSet(PREF_HOSTER_SELECTION_KEY, PREF_HOSTER_SELECTION_DEFAULT)!!

        return document.select("div.tab-pane").mapNotNull { pane ->
            val name = document.selectFirst(".nav-tabs a[href='#${pane.id()}']")?.text()
                ?.takeUnless { it.lowercase() in UNSUPPORTED_SERVERS }
                ?: return@mapNotNull null
            serverKey(name)?.let { if (it !in selection) return@mapNotNull null }
            val link = pane.select("a[href]").firstOrNull { it.text().episodeKey() == key } ?: return@mapNotNull null
            Hoster(hosterUrl = link.absUrl("href"), hosterName = name)
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)
        return sortedByDescending { serverKey(it.hosterName) == preferred }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val document = client.get(hoster.hosterUrl).useAsJsoup()
        val embedUrl = document.selectFirst("#player-embed iframe[src]")?.absUrl("src")
            ?: document.selectFirst("#player-embed a[href]")?.absUrl("href")
            ?: return emptyList()
        val host = embedUrl.toHttpUrlOrNull()?.host ?: return emptyList()
        // The embed's host decides the extractor, and it can differ from the tab's name.
        val server = hostKey(host) ?: serverKey(hoster.hosterName)
        val selection = preferences.getStringSet(PREF_HOSTER_SELECTION_KEY, PREF_HOSTER_SELECTION_DEFAULT)!!
        if (server !in selection) return emptyList()
        return withContext(Dispatchers.IO) {
            when (server) {
                "voe" -> voeExtractor.videosFromUrl(embedUrl)
                "fmoon" -> filemoonExtractor.videosFromUrl(embedUrl, headers = headers)
                "vidm" -> vidMolyExtractor.videosFromUrl(embedUrl)
                "mp4u" -> mp4uploadExtractor.videosFromUrl(embedUrl, headers)
                "dood" -> doodExtractor.videosFromUrl(embedUrl)
                else -> emptyList()
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }

    private fun hostKey(host: String) = when {
        "voe" in host || "d-ld" in host -> "voe"
        "filemoon" in host -> "fmoon"
        "vidmoly" in host -> "vidm"
        "mp4upload" in host -> "mp4u"
        "dood" in host || "ds2play" in host -> "dood"
        else -> null
    }

    private fun serverKey(name: String): String? {
        val server = name.lowercase()
        return when {
            server == "voe" || server == "v" -> "voe"
            "moon" in server -> "fmoon"
            server.startsWith("vidm") -> "vidm"
            "mp4" in server -> "mp4u"
            "dood" in server -> "dood"
            else -> null
        }
    }

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            default = PREF_HOSTER_DEFAULT,
            title = "Standard-Hoster",
            summary = "%s",
            entries = SERVER_NAMES,
            entryValues = SERVER_KEYS,
        )
        screen.addSetPreference(
            key = PREF_HOSTER_SELECTION_KEY,
            default = PREF_HOSTER_SELECTION_DEFAULT,
            title = "Hoster auswählen",
            summary = "",
            entries = SERVER_NAMES,
            entryValues = SERVER_KEYS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Bevorzugte Qualität",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    // "Ep. 7", "E07" and "7" name the same episode in different server tabs.
    private fun String.episodeKey(): String {
        val key = trim().lowercase().replace(EPISODE_PREFIX_REGEX, "")
        return key.toFloatOrNull()?.toString() ?: key
    }

    companion object {
        private const val EPISODE_LINK_SELECTOR = "div.tab-pane a[href]"

        private val RANGE_REGEX = Regex("""^\s*(?:S\d+\s*:\s*)?E?(\d+)\s*-""")
        private val EPISODE_PREFIX_REGEX = Regex("""^(?:ep\.?\s*|e(?=\d))""")
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")

        private val UNSUPPORTED_SERVERS = setOf("playn", "toastp")

        private val SERVER_NAMES = listOf("Voe", "Filemoon", "VidMoly", "Mp4Upload", "DoodStream")
        private val SERVER_KEYS = listOf("voe", "fmoon", "vidm", "mp4u", "dood")
        private val QUALITIES = listOf("1080", "720", "480", "360")

        private const val PREF_HOSTER_KEY = "preferred_server"
        private const val PREF_HOSTER_DEFAULT = "voe"
        private const val PREF_HOSTER_SELECTION_KEY = "hoster_selection"
        private val PREF_HOSTER_SELECTION_DEFAULT = SERVER_KEYS.toSet()
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
