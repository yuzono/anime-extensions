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
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.useAsJsoup
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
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

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularAnimeSelector(): String = "div.pin-posts-list li.movieItem"

    private fun popularAnimeNextPageSelector(): String = "div.whatever"

    private fun popularRequest(page: Int): Request = GET(baseUrl)

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("href"))
        anime.title = element.select("h1.BottomTitle").text()
        anime.thumbnail_url = element.select("a img").attr("src")
        return anime
    }

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, from: (Element) -> SAnime): AnimesPage = AnimesPage(select(selector).map(from), nextPageSelector?.let { selectFirst(it) } != null)

    // ================================== episodes ==================================

    private fun episodesParse(response: Response): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        fun episodeExtract(element: Element): SEpisode {
            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(element.attr("href"))
            episode.name = element.attr("title")
            return episode
        }
        fun addEpisodes(res: Response, final: Boolean = false) {
            val document = res.useAsJsoup()
            val url = res.request.url.toString()
            if (final) {
                document.select(episodeListSelector()).forEach {
                    val episode = episodeFromElement(it)
                    val season = document.select("div.infoBox div.singleTitle").text()
                    val seasonTxt = season.substringAfter("الموسم ").substringBefore(" ")
                    episode.name = if (season.contains("موسم")) "الموسم $seasonTxt ${episode.name}" else episode.name
                    episodes.add(episode)
                }
            } else if (url.contains("assembly")) {
                document.select("div.salery-list li.movieItem a").forEach {
                    episodes.add(episodeExtract(it))
                }
            } else if (url.contains("serie") || url.contains("season")) {
                if (document.select("div.seasons-list li.movieItem a").isEmpty()) {
                    document.select(episodeListSelector()).forEach {
                        episodes.add(episodeFromElement(it))
                    }
                } else {
                    document.select("div.seasons-list li.movieItem a").forEach {
                        addEpisodes(client.newCall(GET(it.attr("href"))).execute(), true)
                    }
                }
            } else if (url.contains("episode")) {
                document.selectFirst("#breadcrumbs li a[itemprop=url]")?.let {
                    addEpisodes(client.newCall(GET(it.attr("href"))).execute())
                }
            } else {
                val episode = SEpisode.create()
                episode.name = "مشاهدة"
                episode.setUrlWithoutDomain(url)
                episodes.add(episode)
            }
            // document.select(episodeListSelector()).map { episodes.add(episodeFromElement(it)) }
        }
        addEpisodes(response)
        return episodes
    }

    private fun episodeListSelector() = "div.EpsList li a"

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(element.attr("href"))
        episode.name = element.select("a").text()
        episode.episode_number = element.select("a").text().filter { it.isDigit() }.toFloat()
        return episode
    }

    // ================================== video urls ==================================
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = videoList(episode).toHosterList()

    private suspend fun videoList(episode: SEpisode): List<Video> {
        val requestBody = FormBody.Builder().add("View", "1").build()

        val document = client.newCall(POST(baseUrl + episode.url, body = requestBody))
            .await()
            .useAsJsoup()
        return document.select(videoListSelector()).parallelCatchingFlatMap {
            val url = it.attr("data-link")
            extractVideos(url)
        }
    }

    private fun videoListSelector() = "ul.serversList li"

    private suspend fun extractVideos(url: String): List<Video> = when {
        DOOD_REGEX.containsMatchIn(url) -> {
            DoodExtractor(client).videoFromUrl(url, "Dood mirror")?.let(::listOf)
        }

        url.contains("mdbekjwqa") -> {
            MixDropExtractor(client).videoFromUrl(url)
        }

        url.contains("ahvsh") -> {
            val request = client.newCall(GET(url, headers)).awaitSuccess().useAsJsoup()
            val script = request.selectFirst("script:containsData(sources)")!!.data()
            val streamLink = Regex("sources:\\s*\\[\\{\\s*\\t*file:\\s*[\"']([^\"']+)").find(script)!!.groupValues[1]
            val quality = Regex("'qualityLabels'\\s*:\\s*\\{\\s*\".*?\"\\s*:\\s*\"(.*?)\"").find(script)!!.groupValues[1]
            Video(videoUrl = streamLink, videoTitle = "StreamHide: $quality").let(::listOf)
        }

        STREAMWISH_REGEX.containsMatchIn(url) -> {
            streamWishExtractor.videosFromUrl(url)
        }

        url.contains("fanakishtuna") -> {
            val request = client.newCall(GET(url, headers)).awaitSuccess().useAsJsoup()
            val data = request.selectFirst("script:containsData(sources)")!!.data()
            val streamLink = Regex("sources:\\s*\\[\\{\\s*\\t*file:\\s*[\"']([^\"']+)").find(data)!!.groupValues[1]
            listOf(Video(videoUrl = streamLink, videoTitle = "Mirror: High Quality"))
        }

        url.contains("uqload") -> {
            val newURL = url.replace("https://uqload.co/", "https://www.uqload.co/")
            val request = client.newCall(GET(newURL, headers)).awaitSuccess().useAsJsoup()
            val data = request.selectFirst("script:containsData(sources)")!!.data()
            val streamLink = data.substringAfter("sources: [\"").substringBefore("\"]")
            listOf(Video(videoUrl = streamLink, videoTitle = "Uqload: Mirror"))
        }

        else -> null
    } ?: emptyList()

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "1080p")
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle.contains(quality, true)) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // ================================== search ==================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchAnimeNextPageSelector(): String = "div.pagination-two a:contains(›)"

    private fun searchAnimeSelector(): String = "div.catHolder li.movieItem"

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = if (query.isNotBlank()) {
            "$baseUrl/page/$page/?s=$query"
        } else {
            val url = baseUrl
            (if (filters.isEmpty()) getFilterList() else filters).forEach { filter ->
                when (filter) {
                    is CategoryList -> {
                        if (filter.state > 0) {
                            val catQ = getCategoryList()[filter.state].query
                            val catUrl = "$baseUrl/$catQ/?page=$page/"
                            return GET(catUrl, headers)
                        }
                    }

                    else -> {}
                }
            }
            return GET(url, headers)
        }
        return GET(url, headers)
    }

    private fun searchAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("href"))
        anime.title = element.select("h1.BottomTitle").text()
        anime.thumbnail_url = element.select("a img").attr("src")
        return anime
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
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { detailsParse(it.asJsoup()) }.apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        },
    )

    private fun detailsRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.thumbnail_url = document.select("div.single-thumbnail img").attr("src")
        anime.title = document.select("div.infoBox div.singleTitle").text()
        anime.author = document.select("div.LeftBox li:contains(البلد) a").text()
        anime.artist = document.select("div.LeftBox li:contains(القسم) a").text()
        anime.genre = document.select("div.LeftBox li:contains(النوع) a, div.LeftBox li:contains(اللغه) a, div.LeftBox li:contains(السنه) a").joinToString(", ") { it.text() }
        anime.description = document.select("div.infoBox div.extra-content p").text()
        anime.status = if (anime.title.contains("كامل") || anime.title.contains("فيلم")) SAnime.COMPLETED else SAnime.ONGOING
        return anime
    }

    private fun episodeRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    // ================================== latest ==================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestUpdatesSelector(): String = "section.main-section li.movieItem"

    private fun latestUpdatesNextPageSelector(): String = "div.pagination ul.page-numbers li a.next"

    private fun latestRequest(page: Int): Request = GET("$baseUrl/?page=$page/")

    private fun latestUpdatesFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("href"))
        anime.title = element.select("h1.BottomTitle").text()
        anime.thumbnail_url = element.select("a img").attr("src")
        return anime
    }

    // ================================== preferences ==================================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p", "240p", "DoodStream", "Uqload")
            entryValues = arrayOf("1080", "720", "480", "360", "240", "Dood", "Uqload")
            setDefaultValue("1080")
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    // like|kharabnahk
    companion object {
        private val DOOD_REGEX = Regex("(do*d(?:stream)?\\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream))/[de]/([0-9a-zA-Z]+)|ds2play")
        private val STREAMWISH_REGEX = Regex("ajmidyad|alhayabambi|atabknh[ks]|https://.*\\.sbs/e/")
    }
}
