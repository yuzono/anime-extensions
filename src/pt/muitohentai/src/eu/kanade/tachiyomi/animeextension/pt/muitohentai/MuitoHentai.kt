package eu.kanade.tachiyomi.animeextension.pt.muitohentai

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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat

@Source
abstract class MuitoHentai : AniSource() {

    override val supportsLatest = true

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/ranking-hentais/?paginacao=$page", headers)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(POPULAR_SELECTOR, POPULAR_NEXT_PAGE_SELECTOR, ::popularAnimeFromElement)
    }

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        thumbnail_url = element.selectFirst("div.zeroleft > a > img")?.attr("src")
        element.selectFirst("div.lefthentais > div > b:gt(0) > a.series")!!.run {
            setUrlWithoutDomain(attr("href"))
            title = text()
        }
    }

    private fun popularAnimeNextPageSelector() = POPULAR_NEXT_PAGE_SELECTOR

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(GET(baseUrl, headers)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(LATEST_SELECTOR, null, ::latestUpdatesFromElement)
    }

    private fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        val slug = element.selectFirst("a")!!.attr("href")
            .substringAfter("/episodios/")
            .substringBefore("-episodio")
        url = "/info/$slug"
        val img = element.selectFirst("img")!!
        title = img.attr("alt")
        thumbnail_url = img.attr("src")
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(GET("$baseUrl/buscar/$query", headers)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(SEARCH_SELECTOR, null, ::searchAnimeFromElement)
    }

    private fun searchAnimeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
        val img = element.selectFirst("img")!!
        title = img.attr("alt")
        thumbnail_url = img.attr("src")
    }

    private fun Document.toAnimesPage(
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) document.select(EPISODE_LIST_SELECTOR).map(::episodeFromElement).reversed() else episodes,
            )
        }
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        val data = document.selectFirst("div.sheader > div.data")!!
        title = data.selectFirst("h1")!!.text()
        genre = data.selectFirst("div.sgeneros")!!.children()
            .filterNot { it.text().contains(title) }
            .joinToString { it.text() }
        description = data.selectFirst("div#info1 > div.wp-content > p")!!.text()
        thumbnail_url = document.selectFirst("div.sheader > div.poster > img")?.attr("src")
    }

    // ============================== Episodes ==============================
    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        val data = element.selectFirst("div.data")!!
        setUrlWithoutDomain(element.selectFirst("div.poster > div.season_m > a")!!.attr("href"))
        name = data.selectFirst("h3")!!.text().trim()
        date_upload = data.selectFirst("span")?.text()?.parseDate() ?: 0L
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val doc = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use { it.asJsoup() }
        val idplay = doc.selectFirst(VIDEO_LIST_SELECTOR)!!.attr("src").substringAfter("?idplay=")
        val pdoc = client.newCall(GET("https://www.hentaitube.online/players_sites/mt/index.php?idplay=$idplay"))
            .awaitSuccess()
            .use { it.asJsoup() }
        return pdoc
            .select("source")
            .map(::videoFromElement)
            .toHosterList()
    }

    private fun videoFromElement(element: Element): Video {
        val url = element.attr("src")
        return Video(videoUrl = url, videoTitle = element.attr("label"))
    }

    // ============================= Utilities ==============================
    private fun String.parseDate(): Long = runCatching { DATE_FORMATTER.parse(this)?.time }
        .getOrNull() ?: 0L
    companion object {
        private const val POPULAR_SELECTOR = "ul.ul_sidebar > li"
        private const val POPULAR_NEXT_PAGE_SELECTOR = "div.paginacao > a:contains(»)"
        private const val LATEST_SELECTOR = "div.animation-2 > article:contains(Episódio)"
        private const val SEARCH_SELECTOR = "div#archive-content > article > div.poster"
        private const val EPISODE_LIST_SELECTOR = "article.item"
        private const val VIDEO_LIST_SELECTOR = "div.playex > div#option-0 > iframe"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd")
        }
    }
}
