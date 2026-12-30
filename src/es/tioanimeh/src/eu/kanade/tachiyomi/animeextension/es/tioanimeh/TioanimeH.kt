package eu.kanade.tachiyomi.animeextension.es.tioanimeh

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class TioanimeH :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val origen: TioAnimeHFilters.TioAnimeHFiltersData.ORIGEN
        get() = when (name) {
            "TioAnime" -> TioAnimeHFilters.TioAnimeHFiltersData.ORIGEN.ANIME
            else -> TioAnimeHFilters.TioAnimeHFiltersData.ORIGEN.HENTAI
        }

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf(
            "YourUpload",
            "Voe",
            "VidGuard",
            "Okru",
        )
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request = GET("$baseUrl/directorio?p=$page")

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        return AnimesPage(
            document.select(popularAnimeSelector()).map(::popularAnimeFromElement),
            document.select(popularAnimeNextPageSelector()).any(),
        )
    }

    private fun popularAnimeSelector(): String = "ul.animes.list-unstyled.row li.col-6.col-sm-4.col-md-3.col-xl-2"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        url = element.select("article a").attr("href")
        title = element.select("article a h3").text()
        thumbnail_url = baseUrl + element.select("article a div figure img").attr("src")
    }

    private fun popularAnimeNextPageSelector(): String = ".pagination .active ~ li:not(.disabled)"

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        return client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesParse(document) else episodes,
            )
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(document: Document): List<SEpisode> {
        val epInfoScript = document.selectFirst("script:containsData(var episodes = )")!!.data()

        if (epInfoScript.substringAfter("episodes = [").substringBefore("];").isEmpty()) {
            return emptyList()
        }

        val epNumList = epInfoScript.substringAfter("episodes = [").substringBefore("];").split(",")
        val epSlug = epInfoScript.substringAfter("anime_info = [").substringBefore("];").replace("\"", "").split(",")[1]

        return epNumList.map {
            SEpisode.create().apply {
                name = "Episodio $it"
                url = "/ver/$epSlug-$it"
                episode_number = it.toFloat()
            }
        }
    }

    /*--------------------------------Video extractors------------------------------------*/
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()

        val serverList = document.selectFirst("script:containsData(var videos =)")
            ?.data()?.substringAfter("var videos = [[")?.substringBefore("]];")
            ?.replace("\"", "")?.split("],[") ?: return emptyList()

        return serverList.parallelCatchingFlatMapBlocking {
            val servers = it.split(",")
            val serverName = servers[0]
            val serverUrl = servers[1].replace("\\/", "/")
            when (serverName.lowercase()) {
                "voe" -> voeExtractor.videosFromUrl(serverUrl)
                "vidguard" -> vidGuardExtractor.videosFromUrl(serverUrl)
                "okru" -> okruExtractor.videosFromUrl(serverUrl)
                "yourupload" -> yourUploadExtractor.videoFromUrl(serverUrl, headers = headers)
                "mixdrop" -> mixDropExtractor.videosFromUrl(serverUrl)
                else -> universalExtractor.videosFromUrl(serverUrl, headers)
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = TioAnimeHFilters.getSearchParameters(filters, origen)

        return when {
            query.isNotBlank() -> GET("$baseUrl/directorio?q=$query&p=$page", headers)
            params.filter.isNotBlank() -> GET("$baseUrl/directorio${params.getQuery()}&p=$page")
            else -> popularRequest(page)
        }
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        return AnimesPage(
            document.select(searchAnimeSelector()).map(::searchAnimeFromElement),
            document.select(searchAnimeNextPageSelector()).any(),
        )
    }

    private fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.select("h1.title").text()
        description = document.selectFirst("p.sinopsis")!!.ownText()
        genre = document.select("p.genres span.btn.btn-sm.btn-primary.rounded-pill a").joinToString { it.text() }
        thumbnail_url = document.select(".thumb img").attr("abs:src")
        status = parseStatus(document.select("a.btn.btn-success.btn-block.status").text())
    }

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("En emision") -> SAnime.ONGOING
        statusString.contains("Finalizado") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET(baseUrl)

    private fun latestParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        return AnimesPage(
            document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement),
            document.select(latestUpdatesNextPageSelector()).any(),
        )
    }

    private fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    private fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        title = element.select("article a h3").text()
        thumbnail_url = baseUrl + element.select("article a div figure img").attr("src")
        val slug = if (baseUrl.contains("hentai")) "/hentai/" else "/anime/"
        val fixUrl = element.select("article a").attr("href").split("-").toTypedArray()
        val realUrl = fixUrl.copyOf(fixUrl.size - 1).joinToString("-").replace("/ver/", slug)
        setUrlWithoutDomain(realUrl)
    }

    private fun latestUpdatesSelector() = ".episodes li"

    override fun getFilterList(): AnimeFilterList = TioAnimeHFilters.getFilterList(origen)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
