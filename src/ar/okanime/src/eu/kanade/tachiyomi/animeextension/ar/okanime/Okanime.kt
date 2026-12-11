package eu.kanade.tachiyomi.animeextension.ar.okanime

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Okanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(baseUrl).useAsJsoup()
        val animes = document.select(ANIME_CARD_SELECTOR).map(::animeFromElement)
        return AnimesPage(animes, false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = animesPage("$baseUrl/espisode-list?page=$page".toHttpUrl())

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null) {
            if (queryUrl.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = queryUrl.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            val details = animeDetailsParse(client.get("$baseUrl/anime/$id").useAsJsoup()).apply {
                initialized = true
            }
            return AnimesPage(listOf(details), false)
        }

        val url = "$baseUrl/search/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .apply { if (page > 1) addQueryParameter("page", page.toString()) }
            .build()
        return animesPage(url)
    }

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(ANIME_CARD_SELECTOR).map(::animeFromElement)
        val hasNextPage = document.selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        element.selectFirst("div.anime-title > h4 > a")!!.also {
            setUrlWithoutDomain(it.absUrl("href"))
            title = it.text()
        }
        thumbnail_url = element.selectFirst("img")!!.absUrl("src")
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst("div.author-info-title > h1")!!.text()
        genre = document.select("div.review-author-info a").eachText().joinToString()

        val infosdiv = document.selectFirst("div.text-right")!!
        thumbnail_url = infosdiv.selectFirst("img")!!.absUrl("src")
        status = infosdiv.selectFirst("div.full-list-info:contains(حالة الأنمي) a").let {
            when (it?.text() ?: "") {
                "يعرض الان" -> SAnime.ONGOING
                "مكتمل" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
        description = buildString {
            document.selectFirst("div.review-content")
                ?.text()
                ?.let { append("$it\n") }

            infosdiv.select("div.full-list-info").forEach { info ->
                info.select("small")
                    .eachText()
                    .joinToString(": ")
                    .let { append("\n$it") }
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> = document.select("div.row div.episode-card div.anime-title a").map { element ->
        SEpisode.create().apply {
            setUrlWithoutDomain(element.absUrl("href"))
            element.text().also {
                name = it
                episode_number = it.substringAfterLast(" ").toFloatOrNull() ?: 1F
            }
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val hosterSelection = preferences.getStringSet(PREF_HOSTER_SELECTION_KEY, PREF_HOSTER_SELECTION_DEFAULT)!!
        return client.get(baseUrl + episode.url).useAsJsoup()
            .select("a.ep-link")
            .mapNotNull { element ->
                val url = element.absUrl("data-src").ifEmpty { element.attr("data-src") }
                val server = Server.of(url)?.takeIf { it.prefName in hosterSelection }
                    ?: return@mapNotNull null
                val quality = when (element.selectFirst("span")?.text()) {
                    "HD" -> "720p"
                    "FHD" -> "1080p"
                    "SD" -> "480p"
                    else -> "240p"
                }
                Hoster(
                    hosterUrl = url,
                    hosterName = "${server.displayName} - $quality",
                    internalData = quality,
                )
            }
    }

    // Inspirated by JavGuru(all)
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vidBomExtractor by lazy { VidBomExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when (Server.of(url)) {
            Server.DOOD -> withContext(Dispatchers.IO) {
                doodExtractor.videoFromUrl(url, "DoodStream - ${hoster.internalData}")
            }?.let(::listOf)

            Server.MP4UPLOAD -> withContext(Dispatchers.IO) { mp4uploadExtractor.videosFromUrl(url, headers) }
            Server.OKRU -> okruExtractor.videosFromUrl(url)
            Server.VOE -> withContext(Dispatchers.IO) { voeExtractor.videosFromUrl(url) }
            Server.VIDBOM -> withContext(Dispatchers.IO) { vidBomExtractor.videosFromUrl(url) }
            null -> null
        }.orEmpty()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.internalData == quality }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    private enum class Server(val prefName: String, val displayName: String) {
        DOOD("Dood", "DoodStream"),
        MP4UPLOAD("Mp4upload", "Mp4upload"),
        OKRU("Okru", "Okru"),
        VOE("Voe", "Voe"),
        VIDBOM("VidBom", "VidBom"),
        ;

        companion object {
            fun of(url: String): Server? = when {
                "https://doo" in url && "/e/" in url -> DOOD
                "mp4upload" in url -> MP4UPLOAD
                "ok.ru" in url -> OKRU
                "voe.sx" in url -> VOE
                VID_BOM_DOMAINS.any(url::contains) -> VIDBOM
                else -> null
            }
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_HOSTER_SELECTION_KEY
            title = PREF_HOSTER_SELECTION_TITLE
            entries = PREF_HOSTER_SELECTION_ENTRIES
            entryValues = PREF_HOSTER_SELECTION_ENTRIES
            setDefaultValue(PREF_HOSTER_SELECTION_DEFAULT)

            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    companion object {
        const val PREFIX_SEARCH = "id:"

        private const val ANIME_CARD_SELECTOR = "div.container > div.section:last-child div.anime-card"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination > li:last-child:not(.disabled)"

        private val VID_BOM_DOMAINS = listOf("vidbam", "vadbam", "vidbom", "vidbm")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "240p")

        private const val PREF_HOSTER_SELECTION_KEY = "pref_hoster_selection"
        private const val PREF_HOSTER_SELECTION_TITLE = "Enable/Disable hosts"
        private val PREF_HOSTER_SELECTION_ENTRIES = arrayOf("Dood", "Voe", "Mp4upload", "VidBom", "Okru")
        private val PREF_HOSTER_SELECTION_DEFAULT by lazy { PREF_HOSTER_SELECTION_ENTRIES.toSet() }
    }
}
