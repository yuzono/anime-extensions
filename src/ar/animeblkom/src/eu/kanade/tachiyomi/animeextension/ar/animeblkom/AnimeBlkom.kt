package eu.kanade.tachiyomi.animeextension.ar.animeblkom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.useAsJsoup
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeBlkom :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder()
        .add("referer", baseUrl)

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET("$baseUrl/animes-list/?sort_by=rate&page=$page", headers)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        return AnimesPage(
            animes = document.select(popularAnimeSelector()).map(::popularAnimeFromElement),
            hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null,
        )
    }

    private fun popularAnimeSelector() = "div.contents div.poster > a"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        val img = element.selectFirst("img")!!
        thumbnail_url = img.attr("abs:data-original")
        title = img.attr("alt").removeSuffix(" poster")
        setUrlWithoutDomain(element.attr("href"))
    }

    private fun popularAnimeNextPageSelector() = "ul.pagination li.page-item a[rel=next]"

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = if (query.isNotBlank()) {
            "$baseUrl/search?query=$query&page=$page"
        } else {
            filters
                .filterIsInstance<TypeList>()
                .firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { filter ->
                    val genreN = getTypeList()[filter.state].query
                    "$baseUrl/$genreN?page=$page"
                }
                ?: throw Exception("اختر فلتر")
        }
        return GET(url, headers)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        return AnimesPage(
            animes = document.select(searchAnimeSelector()).map(::searchAnimeFromElement),
            hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null,
        )
    }

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    private fun searchAnimeSelector() = popularAnimeSelector()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedAnime = detailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun detailsParse(document: Document) = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.poster img")!!.attr("abs:data-original")
        title = document.selectFirst("div.name span h1")!!.text()
        genre = document.select("p.genres a").joinToString { it.text() }
        description = document.selectFirst("div.story p, div.story")?.text()
        author = document.selectFirst("div:contains(الاستديو) span > a")?.text()
        status = document.selectFirst("div.info-table div:contains(حالة الأنمي) span.info")?.text()?.let {
            when {
                it.contains("مستمر") -> SAnime.ONGOING
                it.contains("مكتمل") -> SAnime.COMPLETED
                else -> null
            }
        } ?: SAnime.UNKNOWN
        artist = document.selectFirst("div:contains(المخرج) > span.info")?.text()
    }

    // ============================== Episodes ==============================
    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        if (document.selectFirst(episodeListSelector()) == null) {
            return oneEpisodeParse(document)
        }
        return document.select(episodeListSelector()).map(::episodeFromElement).reversed()
    }

    private fun oneEpisodeParse(document: Document): List<SEpisode> = SEpisode.create().apply {
        setUrlWithoutDomain(document.location())
        episode_number = 1F
        name = document.selectFirst("div.name.col-xs-12 span h1")!!.text()
    }.let(::listOf)

    private fun episodeListSelector() = "ul.episodes-links li a"

    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))

        val eptitle = element.selectFirst("span:nth-child(3)")!!.text()
        val epNum = eptitle.filter { it.isDigit() }
        episode_number = when {
            epNum.isNotEmpty() -> epNum.toFloatOrNull() ?: 1F
            else -> 1F
        }
        name = eptitle + " :" + element.selectFirst("span:nth-child(1)")!!.text()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoRequest(episode: SEpisode) = GET(baseUrl + episode.url, headers)

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return document.select("span.server a").parallelCatchingFlatMapBlocking {
            extractVideos(it)
        }
    }

    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }

    private suspend fun extractVideos(element: Element): List<Video> {
        val url = element.attr("data-src").replace("http://", "https://")
        return when {
            ".vid4up" in url || "Blkom" in element.text() -> {
                val videoDoc = client.newCall(GET(url, headers))
                    .awaitSuccess()
                    .useAsJsoup()
                videoDoc.select(videoListSelector()).map(::videoFromElement)
            }

            "ok.ru" in url -> okruExtractor.videosFromUrl(url)

            "mp4upload" in url -> mp4uploadExtractor.videosFromUrl(url, headers)

            else -> emptyList()
        }
    }

    private fun videoListSelector() = "source"

    private fun videoFromElement(element: Element): Video {
        val videoUrl = element.attr("src")
        return Video(videoUrl = videoUrl, videoTitle = "Blkom - " + element.attr("label"), headers = headers)
    }

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("الفلترات مش هتشتغل لو بتبحث او وهي فاضيه"),
        TypeList(typesName),
    )

    private class TypeList(types: Array<String>) : AnimeFilter.Select<String>("نوع الأنمي", types)
    private data class Type(val name: String, val query: String)
    private val typesName = getTypeList().map {
        it.name
    }.toTypedArray()

    private fun getTypeList() = listOf(
        Type("اختر", ""),
        Type("قائمة الأنمي", "anime-list"),
        Type(" قائمة المسلسلات ", "series-list"),
        Type(" قائمة الأفلام ", "movie-list"),
        Type(" قائمة الأوفا ", "ova-list"),
        Type(" قائمة الأونا ", "ona-list"),
        Type(" قائمة الحلقات خاصة ", "special-list"),
    )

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
    }

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "240p")
    }
}
