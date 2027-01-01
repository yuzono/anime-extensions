package eu.kanade.tachiyomi.animeextension.en.aether

import android.text.InputType
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Aether :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds)

    private val tmdbHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Authorization", "Bearer $TMDB_BEARER_TOKEN")
            .set("Accept", "application/json")
            .build()
    }

    private val aetherHeaders: Headers
        get() = headers.newBuilder()
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .build()

    private val playlistUtils: PlaylistUtils
        get() = PlaylistUtils(client, aetherHeaders)

    private val proxy: AetherStreamProxy by lazy {
        AetherStreamProxy(client, aetherHeaders).apply { start() }
    }

    private val febboxUiToken: String
        get() = preferences.getString(PREF_FEBBOX_TOKEN_KEY, "").orEmpty().trim()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = "$TMDB_API/trending/all/week".toHttpUrl().newBuilder()
            .addQueryParameter("language", "en-US")
            .addQueryParameter("page", page.toString())
            .build()
        return fetchTmdbPage(url.toString())
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val endpoints = listOf(
            "$TMDB_API/movie/now_playing?language=en-US&page=$page",
            "$TMDB_API/tv/on_the_air?language=en-US&page=$page",
        )
        val pages = endpoints.parallelCatchingMapNotNull { endpoint ->
            val type = if ("/tv/" in endpoint) "tv" else "movie"
            fetchTmdbPage(endpoint, forcedType = type)
        }
        if (pages.isEmpty()) throw IOException("Failed to fetch latest updates from TMDB")
        return AnimesPage(
            animes = pages.flatMap { it.animes },
            hasNextPage = pages.any { it.hasNextPage },
        )
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val trimmedQuery = query.trim()
            parseDeeplink(trimmedQuery)?.let { (mediaType, tmdbId) ->
                val details = client.get(
                    "$TMDB_API/$mediaType/$tmdbId?language=en-US&append_to_response=credits",
                    tmdbHeaders,
                ).parseAs<TmdbDetailsDto>()
                return AnimesPage(listOf(buildDetails("/$mediaType/$tmdbId", details)), hasNextPage = false)
            }

            val url = "$TMDB_API/search/multi".toHttpUrl().newBuilder()
                .addQueryParameter("query", trimmedQuery)
                .addQueryParameter("include_adult", "false")
                .addQueryParameter("language", "en-US")
                .addQueryParameter("page", page.toString())
                .build()
            return fetchTmdbPage(url.toString())
        }

        val mediaType = AetherFilters.selectedType(filters)
        val sortBy = AetherFilters.selectedSort(filters, mediaType)
        val genre = AetherFilters.selectedGenre(filters)

        val url = "$TMDB_API/discover/$mediaType".toHttpUrl().newBuilder()
            .addQueryParameter("language", "en-US")
            .addQueryParameter("sort_by", sortBy)
            .addQueryParameter("page", page.toString())
            .apply {
                if (genre.isNotEmpty()) addQueryParameter("with_genres", genre)
            }
            .build()
        return fetchTmdbPage(url.toString(), forcedType = mediaType)
    }

    override fun getFilterList(): AnimeFilterList = AetherFilters.getFilterList()

    private suspend fun fetchTmdbPage(url: String, forcedType: String? = null): AnimesPage {
        val dto = client.get(url, tmdbHeaders).parseAs<TmdbPageDto>()
        val items = dto.results.mapNotNull { item ->
            val mediaType = forcedType ?: item.mediaType ?: when {
                !item.title.isNullOrBlank() -> "movie"
                !item.name.isNullOrBlank() -> "tv"
                else -> return@mapNotNull null
            }
            if (mediaType != "movie" && mediaType != "tv") return@mapNotNull null
            val displayTitle = item.title?.takeIf(String::isNotBlank)
                ?: item.name?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            SAnime.create().apply {
                this.url = "/$mediaType/${item.id}"
                title = displayTitle
                thumbnail_url = item.posterPath?.let { "$TMDB_IMAGE_BASE/w342$it" }
            }
        }
        return AnimesPage(items, dto.page < dto.totalPages)
    }

    // =========================== Details & Episodes =======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val (mediaType, tmdbId) = parseMediaPath(anime.url)
        val details = if (fetchDetails || fetchEpisodes) {
            client.get("$TMDB_API/$mediaType/$tmdbId?language=en-US&append_to_response=credits", tmdbHeaders)
                .parseAs<TmdbDetailsDto>()
        } else {
            null
        }

        val updatedAnime = if (fetchDetails && details != null) {
            buildDetails(anime.url, details)
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes && details != null) {
            if (mediaType == "movie") {
                buildMovieEpisode(tmdbId, details)
            } else {
                buildTvEpisodes(tmdbId, details)
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun buildDetails(path: String, dto: TmdbDetailsDto): SAnime {
        val displayTitle = dto.title?.takeIf(String::isNotBlank)
            ?: dto.name?.takeIf(String::isNotBlank)
            ?: "Unknown"
        val date = dto.releaseDate?.takeIf(String::isNotBlank)
            ?: dto.firstAirDate?.takeIf(String::isNotBlank)
        val cast = dto.credits?.cast?.take(8)?.map { it.name }.orEmpty()

        val descText = buildString {
            dto.overview?.takeIf(String::isNotBlank)?.let { append(it) }
            if (date != null) {
                if (isNotEmpty()) append("\n\n")
                append("Release: ").append(date)
            }
            if (dto.runtime != null && dto.runtime > 0) {
                append("\nRuntime: ").append(dto.runtime).append(" min")
            }
            if (cast.isNotEmpty()) {
                append("\nCast: ").append(cast.joinToString(", "))
            }
        }.takeIf(String::isNotBlank)

        return SAnime.create().apply {
            url = path
            title = displayTitle
            thumbnail_url = dto.posterPath?.let { "$TMDB_IMAGE_BASE/w500$it" }
            description = descText
            genre = dto.genres.joinToString { it.name }.takeIf(String::isNotBlank)
            status = when (dto.status?.lowercase(Locale.ROOT)) {
                "released", "ended", "canceled" -> SAnime.COMPLETED
                "returning series", "in production", "post production" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            author = cast.firstOrNull()
        }
    }

    private fun buildMovieEpisode(tmdbId: String, dto: TmdbDetailsDto): List<SEpisode> = listOf(
        SEpisode.create().apply {
            url = "/movie/$tmdbId"
            name = "Movie"
            episode_number = 1f
            date_upload = parseDate(dto.releaseDate)
            preview_url = dto.backdropPath?.let { "$TMDB_IMAGE_BASE/w780$it" }
        },
    )

    private suspend fun buildTvEpisodes(tmdbId: String, dto: TmdbDetailsDto): List<SEpisode> {
        val seasons = dto.seasons
            .filter { it.seasonNumber > 0 && it.episodeCount > 0 }
            .sortedBy { it.seasonNumber }

        val allEpisodes = seasons.parallelMap { season ->
            client.get("$TMDB_API/tv/$tmdbId/season/${season.seasonNumber}?language=en-US", tmdbHeaders)
                .parseAs<TmdbSeasonDetailDto>()
        }.flatMap { seasonDetail ->
            seasonDetail.episodes.map { ep ->
                val epLabel = ep.name?.takeIf(String::isNotBlank)?.let { " - $it" }.orEmpty()
                SEpisode.create().apply {
                    url = "/tv/$tmdbId/${ep.seasonNumber}/${ep.episodeNumber}"
                    name = "S${ep.seasonNumber}E${ep.episodeNumber}$epLabel"
                    episode_number = ep.episodeNumber.toFloat()
                    date_upload = parseDate(ep.airDate)
                    preview_url = ep.stillPath?.let { "$TMDB_IMAGE_BASE/w300$it" }
                }
            }
        }

        return allEpisodes.sortedByDescending { ep ->
            val parts = ep.url.trim('/').split('/')
            val season = parts.getOrNull(2)?.toIntOrNull() ?: 0
            val number = parts.getOrNull(3)?.toIntOrNull() ?: 0
            season * 10000 + number
        }
    }

    // =============================== URLs =================================

    override fun getAnimeUrl(anime: SAnime): String {
        val (mediaType, tmdbId) = parseMediaPath(anime.url)
        return "$baseUrl/media/tmdb-$mediaType-$tmdbId"
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val parts = episode.url.trim('/').split('/')
        return when (parts.firstOrNull()) {
            "movie" -> "$baseUrl/media/tmdb-movie-${parts.getOrNull(1)}"
            "tv" -> {
                val id = parts.getOrNull(1)
                val season = parts.getOrNull(2)
                val ep = parts.getOrNull(3)
                if (season != null && ep != null) {
                    "$baseUrl/media/tmdb-tv-$id/$season/$ep"
                } else {
                    "$baseUrl/media/tmdb-tv-$id"
                }
            }
            else -> baseUrl
        }
    }

    // ========================== Hosters & Videos ==========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val mediaPath = episode.url.trimStart('/')
        val hosters = mutableListOf<Hoster>()

        val hardcodedUrl = "$LUL_BASE/hardcoded/$mediaPath/master.m3u8"
        val hardcodedAvailable = runCatching {
            client.get(hardcodedUrl, aetherHeaders, ensureSuccess = false).use { it.isSuccessful }
        }.getOrDefault(false)

        if (hardcodedAvailable) {
            hosters.add(
                Hoster(
                    hosterUrl = getEpisodeUrl(episode),
                    hosterName = "Aether",
                    internalData = AetherHosterData(
                        kind = KIND_HARDCODED,
                        url = hardcodedUrl,
                        mediaPath = mediaPath,
                    ).toJsonString(),
                ),
            )
        }

        val token = febboxUiToken
        if (token.isNotEmpty()) {
            val febboxUrl = "$FEMBOX_BASE/$mediaPath".toHttpUrl().newBuilder()
                .addQueryParameter("ui", token)
                .build()
                .toString()
            hosters.add(
                Hoster(
                    hosterUrl = getEpisodeUrl(episode),
                    hosterName = "FebBox",
                    internalData = AetherHosterData(
                        kind = KIND_FEBBOX,
                        url = febboxUrl,
                        mediaPath = mediaPath,
                    ).toJsonString(),
                ),
            )
        }

        if (hosters.isEmpty()) {
            throw IOException(NO_STREAM_MESSAGE)
        }

        return hosters
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<AetherHosterData>()
        val subtitles = fetchSubtitles(data.mediaPath)

        return withContext(Dispatchers.IO) {
            when (data.kind) {
                KIND_HARDCODED -> fetchHardcodedVideos(data.url, subtitles)
                KIND_FEBBOX -> fetchFebboxVideos(data.url, subtitles)
                else -> emptyList()
            }
        }
    }

    private fun fetchHardcodedVideos(playlistUrl: String, subtitles: List<Track>): List<Video> {
        val extracted = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                referer = "$baseUrl/",
                masterHeaders = aetherHeaders,
                videoHeaders = aetherHeaders,
                videoNameGen = { "Aether - $it" },
                subtitleList = subtitles,
            )
        }.getOrDefault(emptyList())

        val rawVideos = extracted.ifEmpty {
            listOf(
                Video(
                    videoUrl = playlistUrl,
                    videoTitle = "Aether - Auto",
                    headers = aetherHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        // Hardcoded playlists serve MPEG-TS segments behind image headers; route through local proxy.
        return rawVideos.map { video ->
            video.copy(
                videoUrl = proxy.manifestUrl(video.videoUrl),
                headers = null,
            )
        }
    }

    private suspend fun fetchFebboxVideos(url: String, externalSubs: List<Track>): List<Video> {
        val dto = client.get(url, aetherHeaders).parseAs<FemboxResponseDto>()
        val subs = (
            dto.subtitles.mapNotNull { sub ->
                val subUrl = sub.url?.takeIf(String::isNotBlank) ?: sub.file?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val label = sub.label?.takeIf(String::isNotBlank) ?: sub.language?.takeIf(String::isNotBlank) ?: "Subtitle"
                Track(subUrl, label)
            } + externalSubs
            ).distinctBy { it.url }

        return dto.sources.flatMap { source ->
            val streamUrl = source.url?.takeIf(String::isNotBlank) ?: source.file?.takeIf(String::isNotBlank) ?: return@flatMap emptyList()
            val label = source.quality?.takeIf(String::isNotBlank) ?: source.label?.takeIf(String::isNotBlank) ?: "Auto"
            if (".m3u8" in streamUrl || source.type.equals("hls", ignoreCase = true)) {
                val hlsVideos = runCatching {
                    playlistUtils.extractFromHls(
                        playlistUrl = streamUrl,
                        referer = "$baseUrl/",
                        masterHeaders = aetherHeaders,
                        videoHeaders = aetherHeaders,
                        videoNameGen = { "FebBox - $it" },
                        subtitleList = subs,
                    )
                }.getOrDefault(emptyList())
                if (hlsVideos.isNotEmpty()) return@flatMap hlsVideos
            }
            listOf(
                Video(
                    videoUrl = streamUrl,
                    videoTitle = "FebBox - $label",
                    headers = aetherHeaders,
                    subtitleTracks = subs,
                ),
            )
        }
    }

    private suspend fun fetchSubtitles(mediaPath: String): List<Track> = runCatching {
        val url = "$SUB_VDRK_BASE/$mediaPath"
        client.get(url, aetherHeaders, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) return@runCatching emptyList()
            val body = response.body.string().trim()
            if (!body.startsWith("[")) return@runCatching emptyList()
            body.parseAs<List<VdrkSubtitleDto>>().mapNotNull { sub ->
                if (sub.file.isBlank()) null else Track(sub.file, sub.label.ifBlank { "Subtitle" })
            }
        }
    }.getOrDefault(emptyList())

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
        screen.addEditTextPreference(
            key = PREF_FEBBOX_TOKEN_KEY,
            default = "",
            title = "FebBox UI token (optional)",
            summary = "Used with Aether's FebBox server for additional streams",
            inputType = InputType.TYPE_CLASS_TEXT,
        )
    }

    // ============================== Helpers ===============================

    private fun parseDeeplink(query: String): Pair<String, String>? {
        val url = query.toHttpUrlOrNull() ?: return null
        if (url.host.lowercase(Locale.ROOT) !in DEEPLINK_HOSTS) return null
        val match = DEEPLINK_PATH_REGEX.matchEntire(url.encodedPath) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    private fun parseMediaPath(path: String): Pair<String, String> {
        val parts = path.trim('/').split('/')
        val mediaType = parts.getOrNull(0)?.takeIf { it == "movie" || it == "tv" } ?: "movie"
        val tmdbId = parts.getOrNull(1) ?: ""
        return mediaType to tmdbId
    }

    private fun parseDate(date: String?): Long {
        if (date.isNullOrBlank()) return 0L
        return runCatching {
            DATE_FORMAT.get()?.parse(date)?.time ?: 0L
        }.getOrDefault(0L)
    }

    companion object {
        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p"
        private const val LUL_BASE = "https://lul.raccoonunbutteredbagel.zip"
        private const val FEMBOX_BASE = "https://fembox.raccoonunbutteredbagel.zip"
        private const val SUB_VDRK_BASE = "https://sub.vdrk.site/v1"

        // Public read-only TMDB JWT embedded in Aether's frontend bundle.
        private const val TMDB_BEARER_TOKEN =
            "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiI1YjEwYWNhZDFhNjY3ZTQwMDEyMGVjMTc1ZDBjZTFmZCIsIm5iZiI6MTcyNDk1Mjg3MC45NDA4NDcsInN1YiI6IjY2ZDBhOTgyODQ1OWYzM2FmMjBmYjdkNSIsInNjb3BlcyI6WyJhcGlfcmVhZCJdLCJ2ZXJzaW9uIjoxfQ.ScGHs1VZTLGpUKWPG7EA-2T29OPcqW_qpJjKL5Yhrjc"

        private const val KIND_HARDCODED = "hardcoded"
        private const val KIND_FEBBOX = "febbox"

        private const val NO_STREAM_MESSAGE =
            "No direct stream available on Aether's public server for this title. Add a FebBox UI token in extension settings or open this episode in WebView."

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")

        private const val PREF_FEBBOX_TOKEN_KEY = "febbox_ui_token"

        private val DEEPLINK_HOSTS = setOf("aether.st", "aether.cx", "aether.ist")
        private val DEEPLINK_PATH_REGEX = Regex("""^/media/tmdb-(movie|tv)-(\d+)(?:-[^/?#]*)?(?:/.*)?$""")

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private val DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        }
    }
}
