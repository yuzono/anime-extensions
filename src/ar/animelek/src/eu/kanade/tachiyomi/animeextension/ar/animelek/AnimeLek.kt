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
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeLek :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get(baseUrl)
        .useAsJsoup()
        .toAnimesPage(POPULAR_SELECTOR, null, ::popularAnimeFromElement)

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, fromElement: (Element) -> SAnime) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val ahref = element.selectFirst("h3 a")!!
        setUrlWithoutDomain(ahref.attr("href"))
        title = ahref.text()
        thumbnail_url = element.selectFirst("img")?.attr("src")
    }

    // ============================== Episodes ==============================
    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        val text = element.text()
        name = text
        val epNum = text.filter { it.isDigit() }
        episode_number = when {
            epNum.isNotEmpty() -> epNum.toFloatOrNull() ?: 1F
            else -> 1F
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()
        return videosFromElement(document).toHosterList()
    }

    private fun videosFromElement(document: Document): List<Video> {
        val vidbomServers = listOf("vidbam", "vadbam", "vidbom", "vidbm")

        return document.select(VIDEO_LIST_SELECTOR).parallelCatchingFlatMapBlocking { element ->
            val url = element.attr("data-ep-url")
            val qualityy = element.text()

            when {
                vidbomServers.any(url::contains) -> {
                    VidBomExtractor(client).videosFromUrl(url)
                }

                url.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(url, qualityy)
                        ?.let(::listOf).orEmpty()
                }

                url.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(url)
                }

                url.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(url)
                        ?.let(::listOf).orEmpty()
                }

                url.contains("4shared") -> {
                    SharedExtractor(client).videoFromUrl(url, qualityy)
                        ?.let(::listOf).orEmpty()
                }

                else -> emptyList()
            }
        }
    }

    // =============================== Search ===============================
    // TODO: Add search filters
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.get(
        "$baseUrl/search/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .addQueryParameter("page", page.toString())
            .build(),
    )
        .useAsJsoup()
        .toAnimesPage(SEARCH_SELECTOR, SEARCH_NEXT_PAGE_SELECTOR, ::popularAnimeFromElement)

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) document.select(EPISODE_LIST_SELECTOR).map(::episodeFromElement).reversed() else episodes,
        )
    }

    private fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        val infos = document.selectFirst("div.anime-container-infos")!!
        val datas = document.selectFirst("div.anime-container-data")!!
        thumbnail_url = infos.selectFirst("img")!!.attr("src")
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

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/episode/?page=$page")
        .useAsJsoup()
        .toAnimesPage(LATEST_SELECTOR, SEARCH_NEXT_PAGE_SELECTOR, ::popularAnimeFromElement)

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
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    companion object {
        private const val POPULAR_SELECTOR = "div.slider-episode-container div.episodes-card-container"
        private const val SEARCH_SELECTOR = "div.anime-list-content div.anime-card-container"
        private const val SEARCH_NEXT_PAGE_SELECTOR = "li.page-item a[rel=next]"
        private const val LATEST_SELECTOR = "div.episodes-list-content div.episodes-card-container"
        private const val EPISODE_LIST_SELECTOR = "div.ep-card-anime-title-detail h3 a"
        private const val VIDEO_LIST_SELECTOR = "ul#episode-servers li.watch a"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "Doodstream", "StreamTape")
    }
}
