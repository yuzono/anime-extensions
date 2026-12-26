package eu.kanade.tachiyomi.animeextension.en.watchroo

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Watchroo : AniSource() {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val segmentInterceptor = SegmentInterceptor()

    override val streamInterceptors = listOf(segmentInterceptor)

    private val vidsrcExtractor by lazy { VidsrcExtractor(client, headers, segmentInterceptor) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getAnimesPage(tmdbUrl("trending/all/day", page).build(), null)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = tmdbUrl("discover/movie", page)
            .addQueryParameter("sort_by", "primary_release_date.desc")
            .addQueryParameter("primary_release_date.lte", today())
            .addQueryParameter("vote_count.gte", "10")
            .build()
        return getAnimesPage(url, MOVIE)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmed = query.trim()
        val siteUrl = trimmed.toHttpUrlOrNull()
        if (siteUrl != null && siteUrl.host.removePrefix("www.") == baseUrl.toHttpUrl().host) {
            val path = siteUrl.toAnimePath() ?: throw Exception("Unsupported url")
            val anime = SAnime.create().apply { url = path }
            return AnimesPage(listOf(fetchDetails(anime)), false)
        }

        if (trimmed.isNotEmpty()) {
            val url = tmdbUrl("search/multi", page)
                .addQueryParameter("query", trimmed)
                .build()
            return getAnimesPage(url, null)
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.type ?: MOVIE
        val url = tmdbUrl("discover/$type", page).applyFilters(type, filters, today()).build()
        return getAnimesPage(url, type)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    // Site urls: /movie/<slug>-<id>, /tv/<slug>-<id>, /player?type=movie&id=<id>, /player?type=tv&tv_id=<id>&…
    private fun HttpUrl.toAnimePath(): String? {
        val segments = pathSegments.filter { it.isNotEmpty() }
        val (type, id) = when (segments.firstOrNull()) {
            MOVIE, TV -> segments[0] to segments.getOrNull(1)?.substringAfterLast('-')
            "player" -> when (queryParameter("type")) {
                MOVIE -> MOVIE to queryParameter("id")
                TV -> TV to queryParameter("tv_id")
                else -> return null
            }
            else -> return null
        }
        return id?.toLongOrNull()?.let { "/$type/$it" }
    }

    private suspend fun getAnimesPage(url: HttpUrl, defaultType: String?): AnimesPage {
        val data = client.get(url).parseAs<PageDto>()
        val animes = data.results.mapNotNull { it.toSAnime(defaultType) }
        // TMDB serves at most 500 pages.
        return AnimesPage(animes, data.page < minOf(data.totalPages, 500))
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val (type, id) = anime.typeAndId()

        if (type == MOVIE) {
            val movie = getMovie(id)
            return SAnimeUpdate(
                anime = if (fetchDetails) movie.toSAnime(anime) else anime,
                episodes = if (fetchEpisodes) listOf(movieEpisode(id, movie.releaseDate)) else episodes,
            )
        }

        val show = getShow(id)
        return SAnimeUpdate(
            anime = if (fetchDetails) show.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) getShowEpisodes(id, show) else episodes,
        )
    }

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val (type, id) = anime.typeAndId()
        return if (type == MOVIE) getMovie(id).toSAnime(anime) else getShow(id).toSAnime(anime)
    }

    private suspend fun getMovie(id: String): MovieDto {
        val url = tmdbUrl("movie/$id").addQueryParameter("append_to_response", "credits").build()
        return client.get(url).parseAs()
    }

    private suspend fun getShow(id: String): TvDto = client.get(tmdbUrl("tv/$id").build()).parseAs()

    private fun SAnime.typeAndId(): Pair<String, String> {
        val segments = url.trim('/').split('/')
        val type = segments.getOrNull(0)?.takeIf { it == MOVIE || it == TV }
        val id = segments.getOrNull(1)?.takeIf { it.toLongOrNull() != null }
        if (type == null || id == null) throw Exception("Unsupported url: $url")
        return type to id
    }

    // ============================== Episodes ==============================

    private suspend fun getShowEpisodes(id: String, show: TvDto): List<SEpisode> {
        // Season 0 holds specials, which the players don't serve.
        val seasons = show.seasons.map { it.seasonNumber }.filter { it > 0 }.distinct().sorted()
        // TMDB appends at most 20 sub-requests to one call.
        val seasonDtos = seasons.chunked(20).parallelMap { chunk ->
            val url = tmdbUrl("tv/$id")
                .addQueryParameter("append_to_response", chunk.joinToString(",") { "season/$it" })
                .build()
            val data = client.get(url).parseAs<JsonObject>()
            chunk.mapNotNull { data["season/$it"]?.parseAs<SeasonDto>() }
        }.flatten()

        // Episodes that have not aired yet have no stream. Some aired episodes have no air date, so cut
        // the list after the last one that has aired, not at every episode without a date.
        val today = today()
        val sorted = seasonDtos.flatMap { it.episodes }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        val lastAired = sorted.indexOfLast { !it.airDate.isNullOrEmpty() && it.airDate <= today }
        return sorted.take(lastAired + 1)
            .filter { it.airDate.isNullOrEmpty() || it.airDate <= today }
            .mapIndexed { index, episode -> episode.toSEpisode(id, index + 1) }
            .reversed()
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        // The site's "Watchroo 2" server; "Watchroo 1" (moviesapi.to) is gone and "Watchroo 3"
        // (111movies.net) waits on a Cloudflare Turnstile.
        val embedUrl = when (url.queryParameter("type")) {
            MOVIE -> "$VIDSRC_URL/movie/${url.queryParameter("id")}"
            TV -> "$VIDSRC_URL/tv/${url.queryParameter("tv_id")}/${url.queryParameter("season_no")}/${url.queryParameter("episode_no")}"
            else -> throw Exception("Unsupported episode url: ${episode.url}")
        } + "?autoplay=true&serverselector=false"

        val videos = vidsrcExtractor.videosFromUrl(embedUrl)
        if (videos.isEmpty()) throw Exception("Vidsrc has no stream for this title")
        return listOf(Hoster(hosterUrl = embedUrl, hosterName = "Vidsrc", videoList = videos))
    }

    // ============================= Utilities ==============================

    private fun tmdbUrl(path: String, page: Int? = null): HttpUrl.Builder = "$TMDB_URL/$path".toHttpUrl().newBuilder()
        .addQueryParameter("api_key", TMDB_API_KEY)
        .apply { if (page != null) addQueryParameter("page", page.toString()) }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date())

    companion object {
        // The site reads all its metadata from TMDB in the browser, with this key.
        private const val TMDB_URL = "https://api.themoviedb.org/3"
        private const val TMDB_API_KEY = "c54b6269f7ed68656edbde358128bfb6"
        private const val VIDSRC_URL = "https://vidsrc.su"
    }
}
