package eu.kanade.tachiyomi.animeextension.en.myrunningman

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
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
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class MyRunningMan : AniSource() {

    override val supportsLatest = true

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET("$baseUrl/episodes/mostwatched/$page")

    private fun popularParse(response: Response) = response.asJsoup()
        .toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)

    private fun popularAnimeSelector() = "table > tbody > tr"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        element.selectFirst("p > strong > a")!!.run {
            title = text()
            setUrlWithoutDomain(attr("href"))
        }

        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    private fun popularAnimeNextPageSelector() = "li > a[aria-label=Next]"

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET("$baseUrl/episodes/newest/$page")

    private fun latestParse(response: Response) = response.asJsoup()
        .toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)

    private fun latestUpdatesSelector() = popularAnimeSelector()

    private fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    private fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/ep/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response.asJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList) = GET("$baseUrl/_search.php?q=$query", headersBuilder().add("X-Requested-With", "XMLHttpRequest").build())

    @Serializable
    data class ResultDto(val value: String, val label: String)

    private fun searchParse(response: Response): AnimesPage {
        val animes = response.parseAs<List<ResultDto>>().map {
            SAnime.create().apply {
                url = "/ep/" + it.value
                title = it.label
                thumbnail_url = buildString {
                    append("$baseUrl/assets/epimg/${it.value.padStart(3, '0')}")
                    if ((it.value.toIntOrNull() ?: 1) > 396) append("_temp")
                    append(".jpg")
                }
            }
        }

        return AnimesPage(animes, false)
    }

    private fun Document.toAnimesPage(selector: String, next: String?, from: (Element) -> SAnime) = AnimesPage(select(selector).map(from), next?.let { selectFirst(it) } != null)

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
        title = document.selectFirst("div.container h1")!!.text()

        val row = document.selectFirst("div.row")!!
        thumbnail_url = row.selectFirst("p > img")?.absUrl("src")
        artist = row.select("li > a[href*=guest/]").eachText().joinToString().takeIf(String::isNotBlank)
        genre = row.select("li > a[href*=tag/]").eachText().joinToString().takeIf(String::isNotBlank)

        description = row.select("p:has(i.fa)").eachText().joinToString("\n") {
            when {
                it.startsWith("Watches") || it.startsWith("Faves") -> it.substringBefore(" (")
                else -> it
            }
        }

        status = when (document.selectFirst("div.alert:contains(Coming soon)")) {
            null -> SAnime.COMPLETED
            else -> SAnime.ONGOING
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(response: Response): List<SEpisode> {
        val doc = response.asJsoup()
        return listOf(
            SEpisode.create().apply {
                setUrlWithoutDomain(doc.location())
                name = doc.selectFirst("div.container h1")!!.text()
                episode_number = doc.selectFirst("div#userepoptions")
                    ?.attr("data-ep")
                    ?.toFloatOrNull()
                    ?: 1F
                date_upload = doc.selectFirst("p:contains(Broadcast Date)")
                    ?.text()
                    ?.substringAfter(": ")
                    ?.substringBefore(" ")
                    ?.toDate()
                    ?: 0L
            },
        )
    }

    // ============================ Video Links =============================
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoRequest(episode: SEpisode) = GET(baseUrl + episode.url, headers)

    private fun videoParse(response: Response): List<Video> {
        val doc = response.asJsoup()

        return doc.select("a.changePlayer")
            .mapNotNull { getUrlById(it.attr("data-url")) }
            .parallelCatchingFlatMapBlocking { url ->
                when {
                    url.contains("dooo") -> doodExtractor.videosFromUrl(url)
                    url.contains("mixdro") -> mixdropExtractor.videoFromUrl(url, referer = doc.location())
                    url.contains("streamtape.com") -> streamtapeExtractor.videoFromUrl(url)?.let(::listOf)
                    else -> null
                }.orEmpty()
            }
    }

    private fun getUrlById(id: String): String? {
        val decoded = id.replace(Regex("[a-zA-Z]")) {
            val item = it.value
            val offset = if (item.lowercase().single() < 'n') 13 else -13
            Char(item.single().code + offset).toString()
        }

        val videoId = decoded.drop(1)
        return when (decoded.first()) {
            'd' -> "https://dooood.com/e/$videoId"
            'm' -> "https://mixdroop.bz/e/$videoId"
            't' -> "https://streamtape.com/e/$videoId"
            else -> null
        }
    }

    // ============================= Utilities ==============================

    private fun String.toDate(): Long = runCatching { DATE_FORMATTER.parse(trim())?.time }
        .getOrNull() ?: 0L

    companion object {
        const val PREFIX_SEARCH = "id:"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)
        }
    }
}
