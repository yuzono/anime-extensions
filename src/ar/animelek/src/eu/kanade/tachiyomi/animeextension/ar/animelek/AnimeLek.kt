package eu.kanade.tachiyomi.animeextension.ar.animelek

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
import eu.kanade.tachiyomi.animeextension.ar.animelek.extractors.SharedExtractor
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
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeLek :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val vidBomExtractor by lazy { VidBomExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val sharedExtractor by lazy { SharedExtractor(client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(baseUrl).useAsJsoup()
        val animes = document.select(POPULAR_SELECTOR).map(::animeFromElement).distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        val ahref = element.selectFirst("h3 a")!!
        setUrlWithoutDomain(ahref.absUrl("href"))
        title = ahref.text()
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    private fun Document.toAnimesPage(selector: String): AnimesPage {
        val animes = select(selector).map(::animeFromElement).distinctBy { it.url }
        return AnimesPage(animes, selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/episode/?page=$page").useAsJsoup().toAnimesPage(LATEST_SELECTOR)

    // =============================== Search ===============================
    // TODO: Add search filters
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/search/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .addQueryParameter("page", page.toString())
            .build()
        return client.get(url).useAsJsoup().toAnimesPage(SEARCH_SELECTOR)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        val infos = document.selectFirst("div.anime-container-infos")!!
        val datas = document.selectFirst("div.anime-container-data")!!
        thumbnail_url = infos.selectFirst("img")!!.absUrl("src")
        title = datas.selectFirst("h1")!!.text()
        genre = datas.select("ul li > a").joinToString { it.text() }
        status = infos.selectFirst("div.full-list-info:contains(حالة الأنمي) a")?.text()?.let {
            when {
                it.contains("يعرض الان") -> SAnime.ONGOING
                it.contains("مكتمل", true) -> SAnime.COMPLETED
                else -> null
            }
        } ?: SAnime.UNKNOWN

        artist = document.selectFirst("div:contains(المخرج) > span.info")?.text()

        description = buildString {
            append(datas.selectFirst("p.anime-story")!!.text() + "\n\n")

            infos.select("div.full-list-info").forEach {
                append(it.text() + "\n")
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> = document.select(EPISODE_SELECTOR).map(::episodeFromElement).reversed()

    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val text = element.text()
        name = text
        val number = EPISODE_LABEL_REGEX.find(text)?.groupValues?.get(1)
            ?: EPISODE_NUMBER_REGEX.findAll(text).lastOrNull()?.value
        episode_number = number?.toFloatOrNull() ?: 1F
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        return document.select(SERVER_SELECTOR).mapNotNull { element ->
            val url = element.absUrl("data-ep-url").ifEmpty { element.attr("data-ep-url") }
            // Servers no extractor supports used to yield no videos, so leave them out
            if (serverOf(url) == null) return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = element.text().ifEmpty { url.toHttpUrlOrNull()?.host ?: url })
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val quality = hoster.hosterName
        // The extractors here block, so keep them off the caller's thread
        return withContext(Dispatchers.IO) {
            when (serverOf(url)) {
                Server.VIDBOM -> vidBomExtractor.videosFromUrl(url)
                Server.DOOD -> doodExtractor.videoFromUrl(url, quality)?.let(::listOf).orEmpty()
                Server.OKRU -> okruExtractor.videosFromUrl(url)
                Server.STREAMTAPE -> streamTapeExtractor.videoFromUrl(url)?.let(::listOf).orEmpty()
                Server.SHARED -> sharedExtractor.videoFromUrl(url, quality)?.let(::listOf).orEmpty()
                null -> emptyList()
            }
        }
    }

    private enum class Server { VIDBOM, DOOD, OKRU, STREAMTAPE, SHARED }

    private fun serverOf(url: String): Server? = when {
        VIDBOM_SERVERS.any(url::contains) -> Server.VIDBOM
        url.contains("dood") -> Server.DOOD
        url.contains("ok.ru") -> Server.OKRU
        url.contains("streamtape") -> Server.STREAMTAPE
        url.contains("4shared") -> Server.SHARED
        else -> null
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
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
        }
        screen.addPreference(videoQualityPref)
    }

    // ============================= Utilities ==============================
    private val preferredQuality get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferredQuality
        val server = when (quality) {
            "Doodstream" -> Server.DOOD
            "StreamTape" -> Server.STREAMTAPE
            else -> null
        }
        return sortedByDescending {
            if (server != null) serverOf(it.hosterUrl) == server else it.hosterName.contains(quality, ignoreCase = true)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferredQuality
        return sortedByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
    }

    companion object {
        private const val POPULAR_SELECTOR = "div.slider-episode-container div.episodes-card-container"
        private const val LATEST_SELECTOR = "div.episodes-list-content div.episodes-card-container"
        private const val SEARCH_SELECTOR = "div.anime-list-content div.anime-card-container"
        private const val NEXT_PAGE_SELECTOR = "li.page-item a[rel=next]"
        private const val EPISODE_SELECTOR = "div.ep-card-anime-title-detail h3 a"
        private const val SERVER_SELECTOR = "ul#episode-servers li.watch a"

        private val EPISODE_LABEL_REGEX = Regex("""الحلقة\s*(\d+(?:\.\d+)?)""")
        private val EPISODE_NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")

        private val VIDBOM_SERVERS = listOf("vidbam", "vadbam", "vidbom", "vidbm")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "Doodstream", "StreamTape")
    }
}
