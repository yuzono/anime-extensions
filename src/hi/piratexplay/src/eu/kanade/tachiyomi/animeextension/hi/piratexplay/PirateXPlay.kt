package eu.kanade.tachiyomi.animeextension.hi.piratexplay

import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.torofilm.ToroFilm
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class PirateXPlay : ToroFilm() {

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing("category/popular", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.toHttpUrlOrNull() != null) return super.getSearchAnime(page, query, filters)

        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("s", query)
                .addQueryParameter("page", page.toString())
                .build()
            val document = client.get(url).useAsJsoup()
            return AnimesPage(animesFromDocument(document), document.selectFirst("a[href*=page=${page + 1}]") != null)
        }

        val path = filters.filterIsInstance<PathFilter>().firstNotNullOfOrNull { it.toUriPart().ifEmpty { null } }
            ?: "category/series"
        return listing(path, page)
    }

    private suspend fun listing(path: String, page: Int): AnimesPage {
        val document = client.get("$baseUrl/$path/page/$page").useAsJsoup()
        val hasNextPage = document.selectFirst("a[href$=/$path/page/${page + 1}]") != null
        return AnimesPage(animesFromDocument(document), hasNextPage)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the filters, and only the first one set applies"),
        PathFilter("Category", PirateXPlayFilters.CATEGORIES),
        PathFilter("Language", PirateXPlayFilters.LANGUAGES),
        PathFilter("Genre", PirateXPlayFilters.GENRES),
    )

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        val isMovie = anime.url.startsWith("/movies/")
        val info = if (fetchDetails && !isMovie) seasonInfo(slugOf(anime.url)) else null

        return SAnimeUpdate(
            anime = if (fetchDetails) {
                animeDetailsParse(document).apply {
                    url = anime.url
                    info?.tmdb?.let { tmdb ->
                        genre = tmdb.genre?.joinToString()?.ifEmpty { null } ?: genre
                        status = tmdb.parseStatus()
                        tmdb.poster?.let { thumbnail_url = "$TMDB_IMAGE_URL$it" }
                    }
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    // ============================== Episodes ==============================

    // Each season is its own entry, and its episodes come from the episodes api
    override suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        if (anime.url.startsWith("/movies/")) return super.episodeListParse(document, anime)

        val seasonSlugs = document.select("a.season-btn[href*=/series/]")
            .map { slugOf(it.absUrl("href").toHttpUrl().encodedPath) }
            .ifEmpty { listOf(slugOf(anime.url)) }
            .distinct()

        return coroutineScope {
            seasonSlugs.map { slug ->
                async {
                    seasonInfo(slug).episodes.map { episode ->
                        SEpisode.create().apply {
                            url = "/episode/$slug-${episode.season}x${episode.episode}/"
                            name = "S${episode.season} E${episode.episode}"
                            episode_number = episode.episode.toFloat()
                        }
                    }
                }
            }.awaitAll().flatten()
        }.sortedWith(compareByDescending<SEpisode> { seasonFromUrl(it) }.thenByDescending { it.episode_number })
    }

    private suspend fun seasonInfo(slug: String): SeasonDto = client.get("$baseUrl/api/episodes.php?id=$slug")
        .parseAs<SeasonResponse>().data

    private fun slugOf(path: String) = path.trim('/').substringAfterLast('/')

    private fun seasonFromUrl(episode: SEpisode) = SEASON_REGEX.find(episode.url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    // ============================ Video Links =============================

    // Some movies only have the site's server page, which lists the players of one video
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), docHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
        val embeds = document.select("div[id^=options-] iframe, .video-player iframe")
            .mapNotNull { iframe -> iframe.attr("abs:data-src").ifEmpty { iframe.attr("abs:src") }.ifEmpty { null } }
            .distinct()

        return embeds.withIndex().toList()
            .parallelCatchingFlatMap { (index, url) ->
                val players = if (SERVER_PAGE_PATH in url) serverPagePlayers(url) else listOf(url)
                players.flatMap { hostersFromEmbed(it, index + 1) }
            }
            .distinctBy { it.internalData }
            .sortHosters()
    }

    private suspend fun serverPagePlayers(url: String): List<String> = client.get(url, docHeaders).useAsJsoup()
        .select(".server-option[data-link]").map { it.absUrl("data-link") }

    // The site's FirePlayer proxy wraps the player url
    override fun unwrapEmbed(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        if (httpUrl.encodedPath.endsWith("/proxy/play.php")) return httpUrl.queryParameter("url") ?: url
        return url
    }

    override fun isSupportedEmbed(url: String): Boolean = super.isSupportedEmbed(url) || url.toHttpUrlOrNull()?.host?.let { "voe" in it } == true

    override suspend fun extraVideosFromUrl(url: String, prefix: String): List<Video> = when {
        "voe" in url.toHttpUrl().host -> voeExtractor.videosFromUrl(url, prefix)
        else -> emptyList()
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    companion object {
        private const val TMDB_IMAGE_URL = "https://image.tmdb.org/t/p/w500"
        private const val SERVER_PAGE_PATH = "/public/player/"
        private val SEASON_REGEX = Regex("""-(\d+)x\d+/?$""")
    }
}
