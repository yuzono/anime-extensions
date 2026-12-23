package eu.kanade.tachiyomi.animeextension.uk.ufdub

import android.net.Uri
import android.util.Log
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class UFDub : AniSource() {

    override val supportsLatest = true
    private val animeSelector = "div.short"
    private val nextPageSelector = "div.pagi-nav a"

    private val baseUrlWithoutAnime: String get() = baseUrl.toHttpUrl().run { "$scheme://$host" }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun popularRequest(page: Int): Request {
        val body = FormBody.Builder()
            .add("dlenewssortby", "rating")
            .add("dledirection", "desc")
            .add("set_new_sort", "dle_sort_cat_12")
            .add("set_direction_sort", "dle_direction_cat_12")
            .build()
        return POST("$baseUrl/page/$page", body = body)
    }

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()

        anime.setUrlWithoutDomain(element.select("div.m-views").attr("data-link"))
        anime.thumbnail_url = baseUrlWithoutAnime + element.select("div.short-i > img").attr("src")
        anime.title = element.select("div.short-t-or").text()
        return anime
    }

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select(animeSelector).map(::popularAnimeFromElement),
        selectFirst(nextPageSelector) != null,
    )

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun latestRequest(page: Int): Request = GET("$baseUrl/anime/page/$page", headers)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(query)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun searchRequest(query: String): Request {
        val body = FormBody.Builder()
            .add("do", "search")
            .add("subaction", "search")
            .add("full_search", "1")
            .add("result_from", "1")
            .add("story", query)
            .build()
        return POST("$baseUrlWithoutAnime/index.php?do=search", body = body)
    }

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
            val someInfo = document.select("div.full-desc")

            thumbnail_url = baseUrlWithoutAnime + document.select("div.f-poster img").attr("src")
            title = document.select("h1.top-title").text()
            description = document.select("div.full-text p").text()

            someInfo.select(".full-info div.fi-col-item")
                .forEach { ele ->
                    when (ele.select("span").text()) {
                        "Студія:" -> author = ele.select("a").text()
                        "Жанр:" -> genre = ele.select("a").text().replace(" ", ", ")
                    }
                }
            url = anime.url
        }
    }

    // ============================== Episodes ==============================

    private suspend fun episodesParse(anime: SAnime): List<SEpisode> {
        val animePage = client.newCall(GET(getAnimeUrl(anime))).awaitSuccess().use { it.asJsoup() }

        // Get Player URL
        val playerURl = animePage.select("input[value*=https://video.ufdub.com]").attr("value")

        // Parse only player
        val player = client.newCall(GET(playerURl))
            .execute()
            .asJsoup().select("script").html()

        // Parse all episodes
        val regexUFDubEpisodes = """https:\/\/ufdub.com\/video\/VIDEOS\.php\?(.*?)'""".toRegex()
        val matchResult = regexUFDubEpisodes.findAll(player)

        // Add to SEpisode
        val episodeList = mutableListOf<SEpisode>()
        for (item: MatchResult in matchResult) {
            val parsedUrl = Uri.parse(item.value)

            val episode = SEpisode.create()

            episode.name = parsedUrl.getQueryParameter("Seriya")!!
            episode.url = item.value.dropLast(1) // Drop '
            episodeList.add(episode)
        }

        return episodeList.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = videoList(episode).toHosterList()

    private suspend fun videoList(episode: SEpisode): List<Video> {
        val videoUrl = client.newCall(GET(episode.url)).execute().use { it.request.url.toString() }.replace("dl=1", "raw=1")
        Log.d("fetchVideoList", videoUrl)
        val video = Video(videoUrl = videoUrl, videoTitle = "Quality")
        return listOf(video)
    }
}
