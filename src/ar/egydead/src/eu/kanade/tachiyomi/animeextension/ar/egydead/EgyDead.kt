package eu.kanade.tachiyomi.animeextension.ar.egydead

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megamaxmultiserver.MegaMaxMultiServer
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        val hasNextPage = document.selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    // ================================== search ==================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val document = client.get(searchAnimeUrl(page, query, filters)).useAsJsoup()
        val animes = document.select("div.catHolder li.movieItem").map(::animeFromElement)
        val hasNextPage = document.selectFirst("div.pagination-two a:contains(›), $NEXT_PAGE_SELECTOR") != null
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
        return "$baseUrl/?page=$page/"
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
        CatUnit("افلام اجنبى", "category/english-movies"),
        CatUnit("افلام اسلام الجيزاوى", "category/eslamgizawy-movies"),
        CatUnit("افلام انمى", "category/افلام-انمي"),
        CatUnit("افلام تركيه", "category/افلام-تركية"),
        CatUnit("افلام اسيويه", "category/افلام-اسيوية"),
        CatUnit("افلام مدبلجة", "category/english-movies/english-movies-dubbed"),
        CatUnit("سلاسل افلام", "assembly"),
        CatUnit("مسلسلات اجنبية", "series-category/english-series"),
        CatUnit("مسلسلات انمى", "series-category/anime-series"),
        CatUnit("مسلسلات تركية", "series-category/turkish-series"),
        CatUnit("مسلسلات اسيوىة", "series-category/asian-series"),
        CatUnit("مسلسلات لاتينية", "series-category/latino-series"),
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
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val megaMax by lazy { MegaMaxMultiServer(client, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    private val filemoonHeaders
        get() = headers.newBuilder()
            .set("X-Embed-Origin", baseUrl.toHttpUrl().host)
            .build()

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val requestBody = FormBody.Builder().add("View", "1").build()
        val document = client.post(baseUrl + episode.url, requestBody).useAsJsoup()
        return document.select(SERVER_SELECTOR).mapNotNull {
            val url = it.absUrl("data-link")
            val name = it.text()
            val server = serverOf(url, name) ?: return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = name.ifEmpty { server.label })
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val server = serverOf(hoster.hosterUrl, hoster.hosterName) ?: return emptyList()
        if (server != Server.MEGAMAX) return extractVideos(server, hoster.hosterUrl, hoster.hosterName, null)

        // MegaMax lists every quality of the file on several hosts
        val mirrors = withContext(Dispatchers.IO) { megaMax.extractUrls(hoster.hosterUrl) }
        return mirrors.parallelCatchingFlatMap { mirror ->
            val mirrorServer = serverOf(mirror.url, mirror.name)?.takeIf { it != Server.MEGAMAX }
                ?: return@parallelCatchingFlatMap emptyList()
            extractVideos(mirrorServer, mirror.url, mirror.name, mirror.quality)
        }
    }

    // Dood, MixDrop and Uqload add their own host name to the title
    private suspend fun extractVideos(server: Server, url: String, name: String, quality: String?): List<Video> {
        val prefix = listOfNotNull(name, quality).joinToString(" ", postfix = " - ")
        return extractorVideos(server, url, prefix, quality)
    }

    private suspend fun extractorVideos(server: Server, url: String, prefix: String, quality: String?): List<Video> = when (server) {
        Server.MEGAMAX -> emptyList()

        Server.DOOD -> withContext(Dispatchers.IO) {
            listOfNotNull(doodExtractor.videoFromUrl(url, quality))
        }

        Server.MIXDROP -> withContext(Dispatchers.IO) {
            mixDropExtractor.videoFromUrl(url, prefix = quality?.let { "$it " }.orEmpty())
        }

        Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url) { "$prefix$it" }

        Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url) { "$prefix$it" }

        Server.FILEMOON -> withContext(Dispatchers.IO) {
            filemoonExtractor.videosFromUrl(url.toEmbedUrl(), prefix, filemoonHeaders, "$baseUrl/")
        }

        Server.VOE -> withContext(Dispatchers.IO) {
            voeExtractor.videosFromUrl(url, prefix)
        }

        Server.UQLOAD -> uqloadExtractor.videosFromUrl(url, quality.orEmpty())

        Server.STREAMHIDE -> {
            val script = client.get(url).useAsJsoup().selectFirst("script:containsData(sources)")!!.data()
            val streamLink = SOURCES_FILE_REGEX.find(script)!!.groupValues[1]
            val quality = QUALITY_LABELS_REGEX.find(script)!!.groupValues[1]
            listOf(Video(videoUrl = streamLink, videoTitle = "StreamHide: $quality"))
        }

        Server.MIRROR -> {
            val data = client.get(url).useAsJsoup().selectFirst("script:containsData(sources)")!!.data()
            val streamLink = SOURCES_FILE_REGEX.find(data)!!.groupValues[1]
            listOf(Video(videoUrl = streamLink, videoTitle = "Mirror: High Quality"))
        }
    }

    private enum class Server(val label: String) {
        MEGAMAX("MegaMax"),
        DOOD("Dood"),
        MIXDROP("MixDrop"),
        STREAMWISH("StreamWish"),
        VIDHIDE("EarnVids"),
        FILEMOON("Byse"),
        VOE("Voe"),
        UQLOAD("Uqload"),
        STREAMHIDE("StreamHide"),
        MIRROR("Mirror"),
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    // The site's server names outlive its hosts, so match either
    private fun serverOf(url: String, name: String): Server? {
        val label = name.lowercase()
        return when {
            "megamax" in label || MEGAMAX_REGEX.containsMatchIn(url) -> Server.MEGAMAX
            "dood" in label || DOOD_REGEX.containsMatchIn(url) || "playmogo" in url -> Server.DOOD
            "mixdrop" in label || MIXDROP_REGEX.containsMatchIn(url) -> Server.MIXDROP
            "streamhg" in label || "streamwish" in label || STREAMWISH_REGEX.containsMatchIn(url) -> Server.STREAMWISH
            "earnvids" in label || "vidhide" in label || "morencius" in url -> Server.VIDHIDE
            "byse" in label || "byse" in url -> Server.FILEMOON
            "voe" == label || "voe.sx" in url -> Server.VOE
            "uqload" in label || "uqload" in url -> Server.UQLOAD
            "ahvsh" in url -> Server.STREAMHIDE
            "fanakishtuna" in url -> Server.MIRROR
            else -> null
        }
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

        private const val NEXT_PAGE_SELECTOR = "div.pagination ul.page-numbers li a.next"
        private const val SERVER_SELECTOR = "div.mob-servers li[data-link], ul.serversList li[data-link]"

        private val MEGAMAX_REGEX = Regex("""\.sbs/iframe/""")
        private val MIXDROP_REGEX = Regex("mixdrop|mxdrop|mdbekjwqa")
        private val DOOD_REGEX = Regex("(do*d(?:stream)?\\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream))/[de]/([0-9a-zA-Z]+)|ds2play")
        private val STREAMWISH_REGEX = Regex("ajmidyad|alhayabambi|atabknh[ks]|hgcloud|streamwish|https://.*\\.sbs/e/")
        private val EPISODE_NUMBER_REGEX = Regex("""حلق[ةه]\s*(\d+(?:\.\d+)?)""")
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val SOURCES_FILE_REGEX = Regex("sources:\\s*\\[\\{\\s*\\t*file:\\s*[\"']([^\"']+)")
        private val QUALITY_LABELS_REGEX = Regex("'qualityLabels'\\s*:\\s*\\{\\s*\".*?\"\\s*:\\s*\"(.*?)\"")
    }
}
