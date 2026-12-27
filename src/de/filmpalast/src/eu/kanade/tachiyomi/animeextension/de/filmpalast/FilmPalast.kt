package eu.kanade.tachiyomi.animeextension.de.filmpalast

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors.FirestreamExtractor
import eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors.FlyFileExtractor
import eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors.VidaraExtractor
import eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors.VixeoExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class FilmPalast :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage("$baseUrl/movies/top/page/$page")

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = animesPage("$baseUrl/page/$page")

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // The site answers 404 to an encoded slash.
        val title = query.replace('/', ' ').trim()
        val segments = if (title.isNotEmpty()) {
            listOf("search", "title", title)
        } else {
            filters.toPathSegments()
        }
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            segments.forEach(::addPathSegment)
            addPathSegment(page.toString())
        }.build()
        return animesPage(url)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private suspend fun animesPage(url: String): AnimesPage = animesPage(url.toHttpUrl())

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("article.liste > a").map(::animeFromElement)
        val hasNextPage = document.selectFirst("a.pageing:contains(vorwärts)") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.attr("title")
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h2.bgDark")!!.text()
        thumbnail_url = document.selectFirst("img.cover2")?.absUrl("src")
        genre = document.detailLinks("Genre")
        author = document.detailLinks("Regie")
        artist = document.detailLinks("Schauspieler")
        description = buildString {
            document.selectFirst("#detail-content-list span[itemprop=description]")?.text()?.let(::append)
            val info = document.selectFirst("#detail-content-list > li")?.text().orEmpty()
            listOfNotNull(
                RELEASE_REGEX.find(info)?.let { "Veröffentlicht: ${it.groupValues[1]}" },
                RUNTIME_REGEX.find(info)?.let { "Spielzeit: ${it.groupValues[1]}" },
            ).takeIf { it.isNotEmpty() }?.let {
                if (isNotEmpty()) append("\n\n")
                append(it.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        status = if (document.isSeries()) SAnime.UNKNOWN else SAnime.COMPLETED
        initialized = true
    }

    private fun Document.detailLinks(label: String): String? = select("#detail-content-list > li:has(> p:contains($label)) > span > a")
        .map { it.text() }
        .filter(String::isNotEmpty)
        .joinToString()
        .takeIf(String::isNotEmpty)

    // ============================== Episodes ==============================

    // A series episode's page lists every episode of every season.
    private fun Document.isSeries() = selectFirst(SERIES_EPISODE_SELECTOR) != null

    private fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        if (!document.isSeries()) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Film"
                    episode_number = 1F
                },
            )
        }

        return document.select(SERIES_EPISODE_SELECTOR)
            .distinctBy { it.absUrl("href") }
            .mapIndexed { index, element ->
                SEpisode.create().apply {
                    setUrlWithoutDomain(element.absUrl("href"))
                    val text = element.ownText()
                    name = EPISODE_REGEX.find(text)?.destructured
                        ?.let { (season, episode) -> "Staffel ${season.toInt()} Folge ${episode.toInt()}" }
                        ?: text
                    episode_number = (index + 1).toFloat()
                }
            }
            .reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val selection = preferences.getStringSet(PREF_SELECTION_KEY, PREF_SELECTION_DEFAULT)!!

        val servers = document.select("ul.currentStreamLinks").mapNotNull { block ->
            val server = Server.fromName(block.selectFirst("p.hostName")?.text())
                ?.takeIf { it.key in selection }
                ?: return@mapNotNull null
            val link = block.selectFirst("li > a") ?: return@mapNotNull null
            val url = link.absUrl("href").ifEmpty { link.absUrl("data-player-url") }
                .ifEmpty { return@mapNotNull null }
            server to url
        }
        val counts = servers.groupingBy { it.first }.eachCount()
        val seen = mutableMapOf<Server, Int>()

        return servers.map { (server, url) ->
            val index = seen.getOrElse(server) { 0 } + 1
            seen[server] = index
            Hoster(
                hosterUrl = url,
                hosterName = if (counts.getValue(server) > 1) "${server.label} $index" else server.label,
                internalData = server.key,
            )
        }
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val firestreamExtractor by lazy { FirestreamExtractor(client, headers) }
    private val vixeoExtractor by lazy { VixeoExtractor(client, headers) }
    private val flyFileExtractor by lazy { FlyFileExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.fromKey(hoster.internalData)) {
            Server.VOE -> voeExtractor.videosFromUrl(url)
            Server.VIDARA -> vidaraExtractor.videosFromUrl(url)
            Server.FIRESTREAM -> firestreamExtractor.videosFromUrl(url)
            Server.VIXEO -> vixeoExtractor.videosFromUrl(url)
            Server.FLYFILE -> flyFileExtractor.videosFromUrl(url)
            null -> emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val hoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)!!
        return sortedByDescending { it.internalData == hoster }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    private enum class Server(val key: String, val label: String) {
        VOE("voe", "VOE"),
        VIDARA("vidara", "Vidara"),
        FIRESTREAM("firestream", "Firestream"),
        VIXEO("vixeo", "Vixeo"),
        FLYFILE("flyfile", "FlyFile"),
        ;

        companion object {
            fun fromName(name: String?): Server? {
                val lowercase = name?.lowercase() ?: return null
                return entries.firstOrNull { lowercase.startsWith(it.key) }
            }

            fun fromKey(key: String): Server? = entries.firstOrNull { it.key == key }
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = "Standard-Hoster"
            entries = Server.entries.map { it.label }.toTypedArray()
            entryValues = Server.entries.map { it.key }.toTypedArray()
            setDefaultValue(PREF_HOSTER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Bevorzugte Qualität"
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_SELECTION_KEY
            title = "Hoster auswählen"
            entries = Server.entries.map { it.label }.toTypedArray()
            entryValues = Server.entries.map { it.key }.toTypedArray()
            setDefaultValue(PREF_SELECTION_DEFAULT)
        }.also(screen::addPreference)
    }

    companion object {
        private const val SERIES_EPISODE_SELECTOR = "ul.staffelEpisodenList a.getStaffelStream[href]"
        private val RELEASE_REGEX = Regex("""Veröffentlicht:\s*(\d{4})""")
        private val RUNTIME_REGEX = Regex("""Spielzeit:\s*(\d+\s*min)""")
        private val EPISODE_REGEX = Regex("""\bS(\d+)E(\d+)$""", RegexOption.IGNORE_CASE)

        private const val PREF_HOSTER_KEY = "pref_hoster"
        private const val PREF_HOSTER_DEFAULT = "voe"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")

        private const val PREF_SELECTION_KEY = "pref_hoster_selection"
        private val PREF_SELECTION_DEFAULT = Server.entries.map { it.key }.toSet()
    }
}
