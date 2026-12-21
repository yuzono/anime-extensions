package eu.kanade.tachiyomi.animeextension.en.watchroo

import android.net.Uri
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Watchroo :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val apiUrl = "https://api.themoviedb.org/3"

    /**
     * TMDB API key used by watchroo.com's own client config
     * (/_next/static/chunks/3qw0sofwx0l6d.js). The site embeds a bearer token
     * whose JWT `aud` claim is this key; the site fetches all metadata from the
     * TMDB API v3 with that account credential.
     */
    private val tmdbApiKey = "c54b6269f7ed68656edbde358128bfb6"

    // ============================== moviesapi.to ==============================
    // Watchroo's player iframes moviesapi.to and that SPA resolves streams through
    // its "vidora" API. We call that API directly.
    private val moviesApiBaseUrl = "https://moviesapi.to"
    private val xPlayerKey = "3a67e8866ae1d2bb9e81fe7f73315a56eb3bdf5e3e755c7554c8be6910aa6b13"

    private val moviesApiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$moviesApiBaseUrl/")
            .set("Origin", moviesApiBaseUrl)
            .set("x-player-key", xPlayerKey)
            .set("Accept", "application/json, text/plain, */*")
            .build()
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)
        .add("Accept", "application/json, text/plain, */*")

    private val playlistUtils by lazy { PlaylistUtils(client, moviesApiHeaders) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val request = GET("$apiUrl/trending/all/day?page=$page&api_key=$tmdbApiKey", headers)
        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        AnimesPage(animes, hasNext)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val request = GET(
            "$apiUrl/discover/movie?page=$page&sort_by=primary_release_date.desc&vote_count.gte=10&api_key=$tmdbApiKey",
            headers,
        )
        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        AnimesPage(animes, hasNext)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val request = if (query.isNotBlank()) {
            GET("$apiUrl/search/multi?query=${Uri.encode(query)}&page=$page&api_key=$tmdbApiKey", headers)
        } else {
            var mediaType = "trending"
            var sortBy = "popularity.desc"
            val genreIds = mutableListOf<String>()

            for (filter in filters) {
                when (filter) {
                    is Filters.MediaTypeFilter -> mediaType = filter.selected

                    is Filters.SortFilter -> sortBy = filter.selected

                    is Filters.GenreFilter -> {
                        filter.state.forEach { check ->
                            if (check.state) genreIds.add(check.value)
                        }
                    }

                    else -> {}
                }
            }

            val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
            val endpoint = when (mediaType) {
                "movie" -> "$apiUrl/discover/movie?page=$page&sort_by=$sortBy$genreParam&api_key=$tmdbApiKey"
                "tv" -> "$apiUrl/discover/tv?page=$page&sort_by=$sortBy$genreParam&api_key=$tmdbApiKey"
                else -> "$apiUrl/trending/all/day?page=$page&api_key=$tmdbApiKey"
            }
            GET(endpoint, headers)
        }

        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val isMovie = anime.url.contains("movie")
        val id = anime.url.substringAfterLast("/").substringBefore("?")

        val tvDetails = if (!isMovie && (fetchDetails || fetchEpisodes)) {
            val showId = id.toLongOrNull()
            if (showId != null) {
                runCatching {
                    client.newCall(GET("$apiUrl/tv/$showId?api_key=$tmdbApiKey", headers)).execute().use {
                        it.parseAs<TvDetailsDto>(json)
                    }
                }.getOrNull()
            } else {
                null
            }
        } else {
            null
        }

        val updatedAnime = if (fetchDetails) {
            if (isMovie) {
                runCatching {
                    client.newCall(GET("$apiUrl/movie/$id?api_key=$tmdbApiKey", headers)).execute().use {
                        it.parseAs<MovieDetailsDto>(json).toSAnime(anime.url)
                    }
                }.getOrElse {
                    SAnime.create().apply {
                        url = anime.url
                        title = anime.title
                        thumbnail_url = anime.thumbnail_url
                    }
                }
            } else {
                tvDetails?.toSAnime(anime.url) ?: SAnime.create().apply {
                    url = anime.url
                    title = anime.title
                    thumbnail_url = anime.thumbnail_url
                }
            }
        } else {
            null
        }

        val updatedEpisodes = if (fetchEpisodes) {
            if (isMovie) {
                listOf(
                    SEpisode.create().apply {
                        name = "Full Movie"
                        episode_number = 1f
                        url = "${anime.url}#movie"
                        scanlator = "Movie"
                    },
                )
            } else {
                val showId = id.toLongOrNull()
                if (showId == null) {
                    emptyList()
                } else {
                    val seasonNumbers = (tvDetails?.seasons ?: emptyList())
                        .mapNotNull { it.season_number }
                        .filter { it >= 1 }
                        .sorted()
                    val multiSeason = seasonNumbers.any { it > 1 }

                    seasonNumbers.parallelCatchingFlatMap { seasonNum ->
                        val season = client.newCall(GET("$apiUrl/tv/$showId/season/$seasonNum?api_key=$tmdbApiKey", headers))
                            .execute().use { it.parseAs<SeasonDetailsDto>(json) }
                        (season.episodes ?: emptyList()).map { ep ->
                            val epNum = ep.episode_number ?: 1
                            val episodeNumber = if (multiSeason) ((seasonNum - 1) * 100 + epNum).toFloat() else epNum.toFloat()
                            ep.toSEpisode(showId, seasonNum, episodeNumber)
                        }
                    }.sortedByDescending { it.episode_number }
                }
            }
        } else {
            null
        }

        SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
    }

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val hosters = listOf(
            Hoster(
                hosterName = "MoviesAPI",
                hosterUrl = "moviesapi:${episodeVidoraPath(episode)}",
            ),
        )

        val preferred = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
        return if (preferred == PREF_HOSTER_DEFAULT) hosters else hosters.filter { it.hosterName == preferred }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawUrl = hoster.hosterUrl
        val videos = when {
            rawUrl.startsWith("moviesapi:") -> extractMoviesApi(rawUrl.removePrefix("moviesapi:"))
            else -> emptyList()
        }
        return videos.sortVideos()
    }

    // ============================ Stream Extraction ============================

    /**
     * Calls the vidora API that powers https://moviesapi.to (the embedded player
     * Watchroo uses). Returns an empty list when the title is not available
     * ({"result": false, "message": "Movie not yet encoded"}) so playback can
     * fall through to the next hoster.
     */
    private suspend fun extractMoviesApi(path: String): List<Video> = withContext(Dispatchers.IO) {
        val vidoraUrl = "$moviesApiBaseUrl/api/vidora/v1$path"
        val dto = try {
            client.newCall(GET(vidoraUrl, moviesApiHeaders)).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                response.parseAs<VidoraResponseDto>(json)
            }
        } catch (_: Exception) {
            return@withContext emptyList()
        }
        if (dto.result != true) return@withContext emptyList()

        val videos = mutableListOf<Video>()
        (dto.sources ?: emptyList()).forEach { source ->
            val streamUrl = source.url ?: return@forEach
            val subtitleTracks = (source.tracks ?: emptyList()).mapNotNull { track ->
                val file = track.file ?: return@mapNotNull null
                Track(file, track.label ?: "Unknown")
            }
            try {
                val extracted = playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "$moviesApiBaseUrl/",
                    masterHeaders = moviesApiHeaders,
                    videoHeaders = moviesApiHeaders,
                    videoNameGen = { quality -> "MoviesAPI - $quality" },
                    subtitleList = subtitleTracks,
                )
                // The CDN obfuscates multi-quality masters: variant playlists
                // are served as /cdn/<base64>.js URLs that return a valid m3u8
                // body but with an `application/javascript` content type, which
                // the player can't detect as HLS ("unrecognised file format").
                // For those, hand the player the master URL (.m3u8) and let
                // ExoPlayer resolve the obfuscated variants itself.
                if (extracted.any { it.videoUrl.substringBefore("?").endsWith(".js") }) {
                    videos.add(
                        Video(
                            videoUrl = streamUrl,
                            videoTitle = "MoviesAPI (HLS)",
                            headers = moviesApiHeaders,
                            subtitleTracks = subtitleTracks,
                        ),
                    )
                } else {
                    videos.addAll(extracted)
                }
            } catch (_: Exception) {
                videos.add(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "MoviesAPI (HLS)",
                        headers = moviesApiHeaders,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }
        }
        videos
    }

    // ============================== URL Helpers ==============================
    // episode.url shapes (permanent anchors, never contain ephemeral tokens):
    //   movie: "/movie/550#movie"
    //   tv:    "/tv/94997#season=1&ep=1"
    private fun episodeVidoraPath(episode: SEpisode): String {
        val base = episode.url.substringBefore("#")
        val anchor = episode.url.substringAfter("#", "")
        if (anchor == "movie") return base
        val season = ANCHOR_SEASON.find(anchor)?.groupValues?.get(1) ?: return base
        val ep = ANCHOR_EPISODE.find(anchor)?.groupValues?.get(1) ?: return base
        return "$base/$season/$ep"
    }

    // ============================== Preferences ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Preferred Server",
            summary = "%s",
            entries = listOf(
                "All Servers",
                "MoviesAPI",
            ),
            entryValues = listOf(
                "All Servers",
                "MoviesAPI",
            ),
            default = PREF_HOSTER_DEFAULT,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p", "Auto"),
            entryValues = listOf("1080", "720", "480", "360", "Auto"),
            default = PREF_QUALITY_DEFAULT,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val qualityPref = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(qualityPref, ignoreCase = true) }
                .thenByDescending { getVideoQualityWeight(it.videoTitle) },
        )
    }

    private fun getVideoQualityWeight(title: String): Int {
        val lower = title.lowercase()
        return when {
            lower.contains("4k") || lower.contains("2160p") -> 4000
            lower.contains("1080p") -> 1080
            lower.contains("720p") -> 720
            lower.contains("480p") -> 480
            lower.contains("360p") -> 360
            lower.contains("hevc") || lower.contains("x265") -> 50
            lower.contains("av1") -> 60
            lower.contains("10-bit") || lower.contains("hdr") -> 10
            else -> 0
        }
    }

    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "All Servers"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val ANCHOR_SEASON = Regex("season=(\\d+)")
        private val ANCHOR_EPISODE = Regex("ep=(\\d+)")
    }
}
