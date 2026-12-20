package eu.kanade.tachiyomi.animeextension.de.animestream

import eu.kanade.tachiyomi.animeextension.de.animestream.extractors.MetaExtractor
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
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeStream : AniSource() {

    override val supportsLatest = false

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/series/page/$page/")

    private fun popularAnimeSelector(): String = "div.movies-list div.ml-item"

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("href"))
        anime.thumbnail_url = element.select("a img").attr("data-original")
        anime.title = element.select("a img").attr("alt")
        return anime
    }

    private fun popularAnimeNextPageSelector(): String = "li.active ~ li"

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select(popularAnimeSelector()).map(::popularAnimeFromElement),
        selectFirst(popularAnimeNextPageSelector()) != null,
    )

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun searchRequest(page: Int, query: String): Request = GET("$baseUrl/page/$page/?s=$query")

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) detailsParse(anime) else anime,
        episodes = if (fetchEpisodes) episodesParse(anime) else episodes,
    )

    private suspend fun detailsParse(anime: SAnime): SAnime {
        val document = client.newCall(GET(getAnimeUrl(anime))).awaitSuccess().use { it.asJsoup() }
        return SAnime.create().apply {
            thumbnail_url = document.select("div.thumb img").attr("src")
            title = document.select("div.thumb img").attr("alt")
            description = document.select("div.desc p.f-desc").text()
            status = parseStatus(document.select("div.mvici-right span[itemprop=\"duration\"]").text())
            genre = document.select("div.mvici-left p a[rel=\"category tag\"]").joinToString(", ") { it.text() }
            url = anime.url
        }
    }

    private fun parseStatus(status: String?) = when {
        status == null -> SAnime.UNKNOWN
        status.contains("Abgeschlossen", ignoreCase = true) -> SAnime.ONGOING
        else -> SAnime.COMPLETED
    }

    // ============================== Episodes ==============================

    private suspend fun episodesParse(anime: SAnime): List<SEpisode> {
        val document = client.newCall(GET(getAnimeUrl(anime))).awaitSuccess().use { it.asJsoup() }
        val episodeList = mutableListOf<SEpisode>()
        val episodeElement = document.select("div.les-content a")
        episodeElement.forEach {
            var num = 0
            val episode = nEpisodeFromElement(it, num)
            episodeList.add(episode)
        }

        return episodeList.reversed()
    }

    private fun nEpisodeFromElement(element: Element, num: Int): SEpisode {
        num + 1
        val episode = SEpisode.create()
        episode.episode_number = num.toFloat()
        episode.name = element.text()
        episode.setUrlWithoutDomain(element.attr("href"))
        return episode
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(getEpisodeUrl(episode))).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return videosFromElement(document)
    }

    private fun videosFromElement(document: Document): List<Video> {
        val videoList = mutableListOf<Video>()
        val url = document.select("div a.lnk-lnk").attr("href")
        val quality = "Metastream"
        val video = MetaExtractor(client).videoFromUrl(url, quality)
        if (video != null) {
            videoList.add(video)
        }
        return videoList.reversed()
    }
}
