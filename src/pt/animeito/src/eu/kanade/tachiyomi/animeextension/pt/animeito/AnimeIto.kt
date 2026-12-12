package eu.kanade.tachiyomi.animeextension.pt.animeito

import eu.kanade.tachiyomi.animeextension.pt.animeito.extractors.AnimeItoExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeIto : AnimeStream() {

    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p")
    override val prefQualityDefault = "1080p"

    override val fetchFilters = false

    // Filters: the catalog page (/anime/) accepts keyword + filters in the same GET request
    override fun getFilterList() = AnimeItoFilters.getFilterList()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = try {
        super.getSearchAnime(page, query, filters)
    } catch (e: HttpException) {
        // The site answers 404 when a search/filter combination has no results.
        if (e.code == 404) AnimesPage(emptyList(), false) else throw e
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = "$baseUrl/anime/".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("keyword", query.trim())
            filters.forEach { filter ->
                when (filter) {
                    is AnimeItoFilters.GenreFilter -> filter.state.filter { it.state }.forEach { addQueryParameter("genre[]", it.slug) }
                    is AnimeItoFilters.SelectFilter -> filter.selectedValue().takeIf { it.isNotEmpty() }?.let { addQueryParameter(filter.param, it) }
                    else -> {}
                }
            }
        }.build()
        return GET(url, headers)
    }

    // ============================== Catalog ===============================
    // Popular/latest use the new catalog layout, search results still use the legacy one.
    override fun searchAnimeSelector() = "article.catalog-card > a, div.listupd article a.tip"

    override fun searchAnimeFromElement(element: Element): SAnime = if (element.parent()?.hasClass("catalog-card") == true) {
        SAnime.create().apply {
            setUrlWithoutDomain(element.absUrl("href"))
            title = element.selectFirst("h2")!!.text()
            thumbnail_url = element.selectFirst("img")?.getImageUrl()
        }
    } else {
        super.searchAnimeFromElement(element)
    }

    override fun searchAnimeNextPageSelector() = "nav.catalog-pagination a.next, nav.catalog-pagination li:has(.current) + li a, div.pagination a.next, div.hpage > a.r"

    // ============================== Details ===============================
    override fun animeDetailsParse(document: Document): SAnime = if (document.selectFirst("dl.clean-anime-facts") == null && document.selectFirst("div.info-content > div.spe") != null) {
        super.animeDetailsParse(document)
    } else {
        parseNewLayoutDetails(document)
    }

    private fun parseNewLayoutDetails(document: Document): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst(animeTitleSelector)!!.text()
        thumbnail_url = document.selectFirst("div.clean-anime-poster img, div.thumb > img")?.getImageUrl()
        genre = document.select("div.genxed a").eachText().joinToString()

        val facts = document.select("dl.clean-anime-facts > div").mapNotNull { fact ->
            val label = fact.selectFirst("dt")?.text() ?: return@mapNotNull null
            val value = fact.selectFirst("dd")?.text()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            label to value
        }
        artist = facts.firstOrNull { it.first.startsWith("Est") }?.second

        val statusCandidates = facts.map { it.second } + document.select("div.clean-anime-hero span").eachText()
        status = statusCandidates.map(::parseStatusText).firstOrNull { it != SAnime.UNKNOWN } ?: SAnime.UNKNOWN

        description = buildString {
            document.select(animeDescriptionSelector).lastOrNull()?.text()?.also { append("$it\n\n") }
            document.selectFirst(animeAltNameSelector)?.text()
                ?.takeIf(String::isNotBlank)
                ?.also { append("$animeAltNamePrefix$it\n") }
            facts.forEach { (label, value) -> append("$label: $value\n") }
        }
    }

    private fun parseStatusText(text: String): Int = when (text.lowercase()) {
        "em lançamento", "lançamento", "em andamento", "ongoing" -> SAnime.ONGOING
        "completo", "completed", "finalizado" -> SAnime.COMPLETED
        "hiato", "hiatus" -> SAnime.ON_HIATUS
        "incompleto", "incomplete" -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    // ============================ Video Links =============================

    override fun videoListSelector() = "ul.tabs_videos li"

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = client.get(baseUrl + episode.url)
        .use(::hosterListParse)

    override fun hosterListParse(response: Response): List<Hoster> {
        val episodeUrl = response.request.url.toString()
        return response.useAsJsoup().select(videoListSelector()).map { element ->
            Hoster(
                hosterUrl = episodeUrl,
                hosterName = element.text(),
                internalData = element.attr("value"),
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = getHosterUrl(hoster.internalData)
        return getVideoList(url, hoster.hosterName, hoster.hosterUrl).sortVideos()
    }

    // Preferred quality first, then the highest resolution available.
    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferences.videoSortPref
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(preferred, true) }
                .thenByDescending { qualityRegex.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override suspend fun getHosterUrl(element: Element): String {
        val encodedData = element.attr("value")

        return getHosterUrl(encodedData)
    }

    private val qualityRegex = Regex("""(\d{3,4})p""")

    private val animeitoExtractor by lazy { AnimeItoExtractor(client, headers) }

    private suspend fun getVideoList(url: String, name: String, episodeUrl: String): List<Video> = when {
        // Embed = googlevideo/blogger MP4; Prime = HLS (.image segments via m3u8server)
        "anidrive.click" in url -> animeitoExtractor.videosFromUrl(url, name, episodeUrl)
        else -> emptyList()
    }
}
