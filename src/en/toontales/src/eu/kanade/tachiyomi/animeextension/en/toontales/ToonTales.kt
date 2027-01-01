package eu.kanade.tachiyomi.animeextension.en.toontales

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class ToonTales : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    // Each series in the site's menu is one entry, its shorts are the episodes
    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(allSeries(), false)

    // The site's own search runs on a client-side index, so the series list is filtered here
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val slug = url.pathSegments.getOrNull(1)?.ifEmpty { null }
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != "series" || slug == null) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/series/$slug/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        return AnimesPage(allSeries().filter { it.title.contains(query.trim(), ignoreCase = true) }, false)
    }

    private suspend fun allSeries(): List<SAnime> = client.get("$baseUrl/series/").useAsJsoup()
        .select("a.scard[href]")
        .distinctBy { it.attr("href") }
        .mapNotNull { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = card.selectFirst("h2")?.text()?.ifEmpty { null } ?: return@mapNotNull null
                thumbnail_url = card.selectFirst("img")?.absUrl("src")?.ifEmpty { null }
                description = card.selectFirst("span.t")?.text()?.ifEmpty { null }
            }
        }

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        // The series pages have no art of their own, so the first short's stands in
        thumbnail_url = document.selectFirst("a.c[href*=/short/] img")?.absUrl("src")
        description = document.selectFirst("p.about")?.text()?.ifEmpty { null }
        status = SAnime.COMPLETED
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(firstPage: Document, anime: SAnime): List<SEpisode> {
        val lastPage = firstPage.select("a[href*=/page/]")
            .mapNotNull { PAGE_REGEX.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 1
        val seriesUrl = getAnimeUrl(anime).trimEnd('/')
        val pages = listOf(firstPage) + coroutineScope {
            (2..lastPage).map { page -> async { client.get("$seriesUrl/page/$page/").useAsJsoup() } }.awaitAll()
        }

        val shorts = pages.flatMap { it.select("a.c[href*=/short/]") }.distinctBy { it.attr("href") }
        return shorts.mapIndexed { index, card ->
            SEpisode.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                name = card.selectFirst("b")?.text()?.ifEmpty { null } ?: "Short ${index + 1}"
                episode_number = (index + 1).toFloat()
            }
        }.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val videoUrl = document.selectFirst("video[src]")?.absUrl("src")?.ifEmpty { null }
            ?: document.selectFirst("meta[property=og:video]")?.attr("content")?.ifEmpty { null }
            ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "MP4", headers = headers)).toHosterList()
    }

    companion object {
        private val PAGE_REGEX = Regex("""/page/(\d+)/""")
    }
}
