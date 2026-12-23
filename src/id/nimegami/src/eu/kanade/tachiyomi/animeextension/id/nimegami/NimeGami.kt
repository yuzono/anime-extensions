package eu.kanade.tachiyomi.animeextension.id.nimegami

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.chunkedPairs
import keiyoushi.utils.parallelFlatMapBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy
import keiyoushi.lib.synchrony.Deobfuscator as Synchrony

@Source
abstract class NimeGami : AniSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int) = GET(baseUrl)

    private fun popularAnimeSelector() = "div.wrapper-2-a > article > a"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        thumbnail_url = element.selectFirst("img")!!.attr("data-lazy-src")
        title = element.selectFirst("div.title-post2")!!.text()
    }

    private fun popularAnimeNextPageSelector(): String? = null

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, fromElement: (Element) -> SAnime) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int) = GET("$baseUrl/page/$page")

    private fun latestUpdatesSelector() = "div.post article"

    private fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        element.selectFirst("h2 > a")!!.let {
            setUrlWithoutDomain(it.attr("href"))
            title = it.text()
        }
        thumbnail_url = element.selectFirst("img")!!.attr("srcset").substringBefore(" ")
    }

    private fun latestUpdatesNextPageSelector() = "ul.pagination > li > a:contains(Next)"

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.firstOrNull()?.takeIf(String::isNotBlank)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
            response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
        }
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = animeDetailsParse(response.asJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    // TODO: Add support for search filters
    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList) = GET("$baseUrl/page/$page/?s=$query&post_type=post")

    private fun searchAnimeSelector() = "div.archive > div > article"

    private fun searchAnimeFromElement(element: Element) = latestUpdatesFromElement(element)

    private fun searchAnimeNextPageSelector() = latestUpdatesNextPageSelector()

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
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedAnime = animeDetailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = response.asJsoup().select(episodeListSelector()).map(::episodeFromElement).reversed()
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        thumbnail_url = document.selectFirst("div.coverthumbnail img")!!.attr("src")
        val infosDiv = document.selectFirst("div.info2 > table > tbody")!!
        title = infosDiv.getInfo("Judul:")
            ?: document.selectFirst("h2[itemprop=name]")!!.text()
        genre = infosDiv.getInfo("Kategori")
        artist = infosDiv.getInfo("Studio")
        status = with(document.selectFirst("h1.title")?.text().orEmpty()) {
            when {
                contains("(On-Going)") -> SAnime.ONGOING
                contains("(End)") || contains("(Movie)") -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }

        description = buildString {
            document.select("div#Sinopsis p").eachText().forEach {
                append("$it\n")
            }

            val nonNeeded = listOf("Judul:", "Kategori", "Studio")
            infosDiv.select("tr")
                .eachText()
                .filterNot(nonNeeded::contains)
                .forEach { append("\n$it") }
        }
    }

    private fun Element.getInfo(info: String) = selectFirst("tr:has(td.tablex:contains($info))")?.text()?.substringAfter(": ")

    // ============================== Episodes ==============================
    private fun episodeListSelector() = "div.list_eps_stream > li.select-eps"

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        val num = element.attr("id").substringAfterLast("_")
        episode_number = num.toFloatOrNull() ?: 1F
        name = "Episode $num"
        url = element.attr("data")
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = videoList(episode).toHosterList()

    private suspend fun videoList(episode: SEpisode): List<Video> {
        val qualities = json.decodeFromString<List<VideoQuality>>(episode.url.b64Decode())
        val episodeIndex = episode.episode_number.toInt() - 1
        var usedBunga = false // to prevent repeating the same request to bunga.nimegami
        return qualities.flatMap {
            val quality = it.format
            it.url.mapNotNull { url ->
                if (url.contains("bunga.nimegami")) {
                    if (usedBunga) {
                        return@mapNotNull null
                    } else {
                        usedBunga = true
                    }
                }
                runCatching {
                    extractVideos(url, quality, episodeIndex)
                }.getOrElse { emptyList() }
            }.flatten()
        }
    }

    private fun extractVideos(url: String, quality: String, episodeIndex: Int): List<Video> = with(url) {
        when {
            contains("video.nimegami.id") -> {
                val realUrl = url.substringAfter("url=").substringBefore("&").b64Decode()
                extractVideos(realUrl, quality, episodeIndex)
            }

            contains("berkasdrive") || contains("drive.nimegami") -> {
                client.newCall(GET(url, headers)).execute()
                    .asJsoup()
                    .selectFirst("source[src]")
                    ?.attr("src")
                    ?.let {
                        listOf(Video(videoUrl = it, videoTitle = "Berkasdrive - $quality", headers = headers))
                    } ?: emptyList()
            }

            contains("hxfile.co") -> {
                val embedUrl = when {
                    "embed-" in url -> url
                    else -> url.replace(".co/", ".co/embed-") + ".html"
                }

                client.newCall(GET(embedUrl, headers)).execute()
                    .asJsoup()
                    .selectFirst("script:containsData(eval):containsData(p,a,c,k,e,d)")
                    ?.data()
                    ?.let(JsUnpacker::unpackAndCombine)
                    ?.substringAfter("sources:[", "")
                    ?.substringAfter("file\":\"", "")
                    ?.substringBefore('"')
                    ?.takeIf(String::isNotBlank)
                    ?.let { listOf(Video(videoUrl = it, videoTitle = "HXFile - $quality", headers = headers)) }
                    ?: emptyList()
            }

            contains("bunga.nimegami") -> {
                val episodeUrl = url.replace("select_eps", "eps=$episodeIndex")
                client.newCall(GET(episodeUrl, headers)).execute()
                    .asJsoup()
                    .select("div.server_list ul > li")
                    .map { it.attr("url") to it.text() }
                    .filter { it.first.contains("uservideo") } // naniplay is absurdly slow
                    .parallelFlatMapBlocking(::extractUserVideo)
            }

            else -> emptyList()
        }
    }

    private val urlPartRegex by lazy {
        Regex("\\.(?:title|file) =(?:\n.*?'| ')(.*?)'", RegexOption.MULTILINE)
    }

    private suspend fun extractUserVideo(pair: Pair<String, String>): List<Video> {
        val (url, quality) = pair
        val doc = client.newCall(GET(url, headers)).await().asJsoup()
        val scriptUrl = doc.selectFirst("script[src*=/s/?data]")?.attr("src")
            ?: return emptyList()

        return client.newCall(GET(scriptUrl, headers)).await()
            .body.string()
            .let(Synchrony::deobfuscateScript)
            ?.let(urlPartRegex::findAll)
            ?.map { it.groupValues[1] }
            ?.chunkedPairs()
            ?.map { (part, videoUrl) -> Video(videoUrl = videoUrl, videoTitle = "$quality - $part", headers = headers) }
            ?.toList()
            ?: emptyList()
    }

    @Serializable
    data class VideoQuality(val format: String, val url: List<String>)

    // ============================= Utilities ==============================
    private fun String.b64Decode() = String(Base64.decode(this, Base64.DEFAULT))

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
