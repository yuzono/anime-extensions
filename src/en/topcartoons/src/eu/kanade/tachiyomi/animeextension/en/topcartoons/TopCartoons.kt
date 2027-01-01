package eu.kanade.tachiyomi.animeextension.en.topcartoons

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
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class TopCartoons : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    // The site lists every series on one page
    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(allSeries(), false)

    // Its own search runs on a client-side index, so the series list is filtered here
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != "serie") throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = url.encodedPath }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        return AnimesPage(allSeries().filter { it.title.contains(query.trim(), ignoreCase = true) }, false)
    }

    private suspend fun allSeries(): List<SAnime> = client.get("$baseUrl/serie/").useAsJsoup()
        .select("a.who[href*=/serie/]")
        .map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.selectFirst(".t")!!.text()
                thumbnail_url = element.selectFirst("img")?.absUrl("src")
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
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        description = document.selectFirst(".about")?.text()?.ifEmpty { null }
        status = SAnime.COMPLETED
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun episodeListParse(document: Document): List<SEpisode> = document.select("section.group[id^=season-]")
        .flatMap { season ->
            val seasonNumber = season.id().substringAfter("season-")
            season.select("a.card[href*=/cartoons/]").mapIndexed { index, card ->
                SEpisode.create().apply {
                    setUrlWithoutDomain(card.absUrl("href"))
                    val title = card.selectFirst(".t")?.text().orEmpty()
                    name = "S$seasonNumber E${index + 1}" + if (title.isNotEmpty()) " - $title" else ""
                    episode_number = (index + 1).toFloat()
                }
            }
        }
        .reversed()

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val videoUrl = document.selectFirst("video[src]")?.absUrl("src")?.ifEmpty { null }
            ?: document.selectFirst("meta[property=og:video]")?.attr("content")?.ifEmpty { null }
            ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "MP4", headers = headers)).toHosterList()
    }
}
