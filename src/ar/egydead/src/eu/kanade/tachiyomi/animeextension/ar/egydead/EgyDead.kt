package eu.kanade.tachiyomi.animeextension.ar.egydead

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class EgyDead :
    AniSource(),
    ConfigurableAnimeSource {

    // TODO: Check frequency of url changes to potentially
    // add back overridable baseurl preference

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ================================== popular ==================================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(baseUrl).useAsJsoup()
        val animes = document.select("div.pin-posts-list li.movieItem").map(::animeFromElement)
        return AnimesPage(animes, false)
    }

    private fun animeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("abs:href"))
        anime.title = element.select("h1.BottomTitle").text()
        anime.thumbnail_url = element.select("a img").attr("src")
        return anime
    }

    // ================================== latest ==================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/?page=$page/").useAsJsoup()
        val animes = document.select("section.main-section li.movieItem").map(::animeFromElement)
        val hasNextPage = document.selectFirst("div.pagination ul.page-numbers li a.next") != null
        return AnimesPage(animes, hasNextPage)
    }

    // ================================== search ==================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val document = client.get(searchAnimeUrl(page, query, filters)).useAsJsoup()
        val animes = document.select("div.catHolder li.movieItem").map(::animeFromElement)
        val hasNextPage = document.selectFirst("div.pagination-two a:contains(›)") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        if (query.isNotBlank()) {
            return "$baseUrl/page/$page/".toHttpUrl().newBuilder()
                .addQueryParameter("s", query)
                .build()
                .toString()
        }
        (if (filters.isEmpty()) getFilterList() else filters).forEach { filter ->
            when (filter) {
                is CategoryList -> {
                    if (filter.state > 0) {
                        val catQ = getCategoryList()[filter.state].query
                        return "$baseUrl/$catQ/?page=$page/"
                    }
                }

                else -> {}
            }
        }
        return baseUrl
    }

    override fun getFilterList() = AnimeFilterList(
        CategoryList(categoriesName),
    )

    private class CategoryList(categories: Array<String>) : AnimeFilter.Select<String>("الأقسام", categories)

    private data class CatUnit(val name: String, val query: String)

    private val categoriesName = getCategoryList().map {
        it.name
    }.toTypedArray()

    private fun getCategoryList() = listOf(
        CatUnit("اختر القسم", ""),
        CatUnit("افلام اجنبى", "category/افلام-اجنبي"),
        CatUnit("افلام اسلام الجيزاوى", "category/ترجمات-اسلام-الجيزاوي"),
        CatUnit("افلام انمى", "category/افلام-كرتون"),
        CatUnit("افلام تركيه", "category/افلام-تركية"),
        CatUnit("افلام اسيويه", "category/افلام-اسيوية"),
        CatUnit("افلام مدبلجة", "category/افلام-اجنبية-مدبلجة"),
        CatUnit("سلاسل افلام", "assembly"),
        CatUnit("مسلسلات اجنبية", "series-category/مسلسلات-اجنبي"),
        CatUnit("مسلسلات انمى", "series-category/مسلسلات-انمي"),
        CatUnit("مسلسلات تركية", "series-category/مسلسلات-تركية"),
        CatUnit("مسلسلات اسيوىة", "series-category/مسلسلات-اسيوية"),
        CatUnit("مسلسلات لاتينية", "series-category/مسلسلات-لاتينية"),
        CatUnit("المسلسلات الكاملة", "serie"),
        CatUnit("المواسم الكاملة", "season"),
    )

    // ================================== details ==================================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val response = client.get(baseUrl + anime.url)
        val url = response.request.url.toString()
        val document = response.useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, url) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, original: SAnime): SAnime {
        val anime = SAnime.create()
        anime.url = original.url
        anime.thumbnail_url = document.select("div.single-thumbnail img").attr("src")
        anime.title = document.select("div.infoBox div.singleTitle").text().ifEmpty { original.title }
        anime.author = document.select("div.LeftBox li:contains(البلد) a").text()
        anime.artist = document.select("div.LeftBox li:contains(القسم) a").text()
        anime.genre = document.select("div.LeftBox li:contains(النوع) a, div.LeftBox li:contains(اللغه) a, div.LeftBox li:contains(السنه) a").joinToString { it.text() }
        anime.description = document.select("div.infoBox div.extra-content p").text()
        anime.status = if (anime.title.contains("كامل") || anime.title.contains("فيلم")) SAnime.COMPLETED else SAnime.ONGOING
        return anime
    }

    // ================================== episodes ==================================

    private suspend fun episodeListParse(document: Document, url: String, final: Boolean = false): List<SEpisode> = when {
        final -> {
            val season = document.select("div.infoBox div.singleTitle").text()
            val seasonTxt = season.substringAfter("الموسم ").substringBefore(" ")
            document.select(EPISODE_LIST_SELECTOR).map {
                episodeFromElement(it).apply {
                    if (season.contains("موسم")) name = "الموسم $seasonTxt $name"
                }
            }
        }

        url.contains("assembly") -> {
            document.select("div.salery-list li.movieItem a").map { element ->
                SEpisode.create().apply {
                    setUrlWithoutDomain(element.absUrl("href"))
                    name = element.attr("title")
                }
            }
        }

        url.contains("serie") || url.contains("season") -> {
            val seasons = document.select("div.seasons-list li.movieItem a")
            if (seasons.isEmpty()) {
                document.select(EPISODE_LIST_SELECTOR).map(::episodeFromElement)
            } else {
                seasons.flatMap { followEpisodes(it.absUrl("href"), final = true) }
            }
        }

        url.contains("episode") -> {
            document.selectFirst("#breadcrumbs li a[itemprop=url]")
                ?.let { followEpisodes(it.absUrl("href")) }
                .orEmpty()
        }

        else -> {
            val episode = SEpisode.create()
            episode.name = "مشاهدة"
            episode.setUrlWithoutDomain(url)
            listOf(episode)
        }
    }

    private suspend fun followEpisodes(url: String, final: Boolean = false): List<SEpisode> {
        val response = client.get(url, ensureSuccess = false)
        val requestUrl = response.request.url.toString()
        return episodeListParse(response.useAsJsoup(), requestUrl, final)
    }

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(element.absUrl("href"))
        episode.name = element.text()
        val number = EPISODE_NUMBER_REGEX.find(episode.name)?.groupValues?.get(1)
            ?: NUMBER_REGEX.find(episode.name)?.value
        number?.toFloatOrNull()?.let { episode.episode_number = it }
        return episode
    }

    // ================================== video urls ==================================

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val requestBody = FormBody.Builder().add("View", "1").build()
        val document = client.post(baseUrl + episode.url, requestBody).useAsJsoup()
        return document.select("ul.serversList li").mapNotNull {
            val url = it.absUrl("data-link")
            val server = serverOf(url) ?: return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = server.label)
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when (serverOf(url)) {
            Server.DOOD -> withContext(Dispatchers.IO) {
                listOfNotNull(doodExtractor.videoFromUrl(url, "Dood mirror"))
            }

            Server.MIXDROP -> withContext(Dispatchers.IO) {
                mixDropExtractor.videoFromUrl(url)
            }

            Server.STREAMHIDE -> {
                val script = client.get(url).useAsJsoup().selectFirst("script:containsData(sources)")!!.data()
                val streamLink = SOURCES_FILE_REGEX.find(script)!!.groupValues[1]
                val quality = QUALITY_LABELS_REGEX.find(script)!!.groupValues[1]
                listOf(Video(videoUrl = streamLink, videoTitle = "StreamHide: $quality"))
            }

            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)

            Server.MIRROR -> {
                val data = client.get(url).useAsJsoup().selectFirst("script:containsData(sources)")!!.data()
                val streamLink = SOURCES_FILE_REGEX.find(data)!!.groupValues[1]
                listOf(Video(videoUrl = streamLink, videoTitle = "Mirror: High Quality"))
            }

            Server.UQLOAD -> {
                val newURL = url.replace("https://uqload.co/", "https://www.uqload.co/")
                val data = client.get(newURL).useAsJsoup().selectFirst("script:containsData(sources)")!!.data()
                val streamLink = data.substringAfter("sources: [\"").substringBefore("\"]")
                listOf(Video(videoUrl = streamLink, videoTitle = "Uqload: Mirror"))
            }

            null -> emptyList()
        }
    }

    private enum class Server(val label: String) {
        DOOD("Dood"),
        MIXDROP("MixDrop"),
        STREAMHIDE("StreamHide"),
        STREAMWISH("StreamWish"),
        MIRROR("Mirror"),
        UQLOAD("Uqload"),
    }

    private fun serverOf(url: String): Server? = when {
        DOOD_REGEX.containsMatchIn(url) -> Server.DOOD
        url.contains("mdbekjwqa") -> Server.MIXDROP
        url.contains("ahvsh") -> Server.STREAMHIDE
        STREAMWISH_REGEX.containsMatchIn(url) -> Server.STREAMWISH
        url.contains("fanakishtuna") -> Server.MIRROR
        url.contains("uqload") -> Server.UQLOAD
        else -> null
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(server, true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality, true) }
    }

    // ================================== preferences ==================================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p", "240p", "DoodStream", "Uqload")
            entryValues = arrayOf("1080", "720", "480", "360", "240", "Dood", "Uqload")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    // like|kharabnahk
    companion object {
        private const val EPISODE_LIST_SELECTOR = "div.EpsList li a"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val DOOD_REGEX = Regex("(do*d(?:stream)?\\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream))/[de]/([0-9a-zA-Z]+)|ds2play")
        private val STREAMWISH_REGEX = Regex("ajmidyad|alhayabambi|atabknh[ks]|https://.*\\.sbs/e/")
        private val EPISODE_NUMBER_REGEX = Regex("""حلقة\s*(\d+(?:\.\d+)?)""")
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val SOURCES_FILE_REGEX = Regex("sources:\\s*\\[\\{\\s*\\t*file:\\s*[\"']([^\"']+)")
        private val QUALITY_LABELS_REGEX = Regex("'qualityLabels'\\s*:\\s*\\{\\s*\".*?\"\\s*:\\s*\"(.*?)\"")
    }
}
