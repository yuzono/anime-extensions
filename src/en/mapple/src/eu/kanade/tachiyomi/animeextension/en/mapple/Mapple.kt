package eu.kanade.tachiyomi.animeextension.en.mapple

import android.content.SharedPreferences
import android.text.InputType
import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.BuildConfig
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.await
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.rc4
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.comparisons.thenByDescending
import kotlin.coroutines.cancellation.CancellationException

@Source
@OptIn(ExperimentalSerializationApi::class)
abstract class Mapple :
    AnimeHttpSource(),
    ConfigurableAnimeSource {

    private val preferences: SharedPreferences by getPreferencesLazy {
        clearOldPrefs()
    }

    private val apiUrl = "https://api.themoviedb.org/3"
    private val subtitleApi = "https://sub.wyzie.io"

    // Keep episode-wide hoster resolution bounded while avoiding bursts against upstreams.
    private val hosterResolveSemaphore = Semaphore(3)

    // Keep native source resolution bounded while allowing a second Server 1 source to progress.
    private val serverOneResolveSemaphore = Semaphore(2)

    // Resolution runs independently of getHosterList(), so the hoster screen can render at once.
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preloadLock = Any()
    private val hosterPreloads = mutableMapOf<String, Deferred<List<Video>>>()
    private var activePreloadKey: String? = null
    private var serverOnePreparation: Deferred<ServerOnePreparation>? = null

    // Apply the public-address check to every OkHttp exchange, including redirects and manifest
    // references. Checking the connected socket address avoids DNS-rebinding gaps in URL parsing.
    // Requests carrying session/playback credentials must never follow redirects: query
    // parameters or POST bodies could otherwise be forwarded to a different origin.
    private val credentialClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val mediaClient by lazy {
        client.newBuilder()
            // Resolve and reject private destinations before OkHttp opens a socket. This runs
            // again for every redirect hop; the socket check below remains a second guard.
            .dns { hostname ->
                val addresses = okhttp3.Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { !isPublicNetworkAddress(it) }) {
                    throw java.net.UnknownHostException("Blocked non-public media destination")
                }
                addresses
            }
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (url.scheme != "http" && url.scheme != "https") {
                    throw IOException("Blocked unsupported media URL scheme")
                }
                val address = chain.connection()?.socket()?.inetAddress
                    ?: throw IOException("Unable to verify media destination")
                if (!isPublicNetworkAddress(address)) {
                    throw IOException("Blocked non-public media destination")
                }
                val request = chain.request()
                val scopedVidLinkCookie = request.header(VIDLINK_COOKIE_SCOPE_HEADER) == "1"
                val scopedRequest = if (scopedVidLinkCookie) {
                    val trustedOrigin = url.isHttps && url.host == VIDLINK_DASH_HOST && url.port == 443
                    request.newBuilder()
                        .removeHeader(VIDLINK_COOKIE_SCOPE_HEADER)
                        .apply { if (!trustedOrigin) removeHeader("Cookie") }
                        .build()
                } else {
                    request
                }
                chain.proceed(scopedRequest)
            }
            .build()
    }

    // External API calls carrying seeds or API keys must not forward credentials through redirects.
    // Keep the same DNS/socket destination checks as mediaClient, but require the API to respond
    // directly instead of following a cross-origin redirect.
    private val protectedApiClient by lazy {
        mediaClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    override val supportsLatest = true

    private val customJson by lazy {
        Json {
            explicitNulls = false
            ignoreUnknownKeys = true
        }
    }

    private val EpisodeData.tvSlug: String
        get() = if (type == "tv") "$season-$episode" else ""

    private val playlistUtils by lazy { PlaylistUtils(mediaClient, headers) }

    private val embedSniffer by lazy { EmbedSniffer("$baseUrl/", mediaClient) }

    private val apiKey: String
        get() = preferences.tmdbKeyPref.trim().ifBlank { TMDB_API_KEY }

    private val wyzieApiKey: String
        get() = preferences.wyzieKeyPref.trim().ifBlank { WYZIE_API_KEY }

    @Serializable
    private data class HosterInternalData(
        val hosterKey: String,
        val requestToken: String,
        val playbackToken: String,
        val episodeData: EpisodeData,
        val preferenceKey: String = "",
    )

    @Serializable
    private data class EmbedInternalData(
        val url: String,
        val episodeData: EpisodeData,
        val preferenceKey: String = "",
    )

    private data class ServerOnePreparation(
        val tokens: Pair<String, String>?,
        val subtitles: List<Track>,
    )

    private data class VideasyBackendProfile(
        val apiBase: String,
        val backend: String,
        val sourcesPath: String,
        val playerOrigin: String? = null,
    )

    @Serializable
    private data class VideasySeedDto(val seed: String)

    @Serializable
    private data class VideasyDecryptionRequest(
        val text: String,
        val id: String,
        val seed: String,
    )

    @Serializable
    private class EmptySessionRequest

    @Serializable
    private data class VideasyDecryptionDto(val result: VideasyDecryptedDto)

    @Serializable
    private data class VideasyDecryptedDto(
        val sources: List<VideasySourceDto>? = null,
        val url: String? = null,
        val streams: Map<String, String>? = null,
        val subtitles: List<VideasySubtitleDto> = emptyList(),
    )

    @Serializable
    private data class VideasySourceDto(val url: String, val quality: String? = null)

    @Serializable
    private data class VideasySubtitleDto(
        @JsonNames("file", "src") val url: String? = null,
        @JsonNames("label", "lang", "name") val language: String? = null,
    )

    @Serializable
    private data class VidLinkEncodeDto(val result: String? = null)

    @Serializable
    private data class VidLinkResponseDto(val stream: VidLinkStreamDto? = null)

    @Serializable
    private data class VidLinkStreamDto(
        val playlist: String? = null,
        val playlistHeaders: Map<String, String>? = null,
        val qualities: Map<String, VidLinkQualityDto>? = null,
        val captions: List<VidLinkCaptionDto>? = null,
        val requiresProxy: Boolean? = null,
        val deliveryType: String? = null,
    )

    @Serializable
    private data class VidLinkQualityDto(
        val url: String? = null,
        val type: String? = null,
        val se: Int? = null,
        val ep: Int? = null,
        val headers: Map<String, String>? = null,
        val requiresProxy: Boolean? = null,
    )

    @Serializable
    private data class VidLinkCaptionDto(
        val url: String? = null,
        val language: String? = null,
    )

    @Serializable
    private data class VixSrcApiDto(val src: String = "")

    @Serializable
    private data class VidFastInitResponseDto(
        val status: Int = 0,
        val result: VidFastInitDto? = null,
    )

    @Serializable
    private data class VidFastInitDto(
        val stage1: String? = null,
        val servers: String? = null,
        val stream: String? = null,
        val token: String? = null,
    )

    @Serializable
    private data class VidFastDecryptRequestDto(
        val text: String,
        val version: String = "1",
    )

    @Serializable
    private data class VidFastServersResponseDto(
        val status: Int = 0,
        val result: List<VidFastServerDto>? = null,
    )

    @Serializable
    private data class VidFastServerDto(
        val name: String = "",
        val data: String = "",
        val description: String = "",
    )

    @Serializable
    private data class VidFastStreamResponseDto(
        val status: Int = 0,
        val result: VidFastStreamDto? = null,
    )

    @Serializable
    private data class VidFastStreamDto(
        val url: String? = null,
        val tracks: List<VidFastTrackDto>? = null,
        val noReferrer: Boolean? = null,
    )

    @Serializable
    private data class VidFastTrackDto(
        val file: String? = null,
        val label: String? = null,
    )

    @Serializable
    private data class VidSrcServerListDto(
        val data: List<VidSrcServerDto> = emptyList(),
        val success: Boolean = false,
    )

    @Serializable
    private data class VidSrcServerDto(
        val name: String = "",
        val hash: String = "",
    )

    @Serializable
    private data class VidSrcSourceResponseDto(
        val data: VidSrcSourceDataDto? = null,
        val success: Boolean = false,
    )

    @Serializable
    private data class VidSrcSourceDataDto(
        val source: String? = null,
        val subtitles: List<VidSrcSubtitleDto> = emptyList(),
    )

    @Serializable
    private data class VidSrcSubtitleDto(
        val file: String = "",
        val label: String? = null,
    )

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("trending")
            addPathSegment("all")
            addPathSegment("week")
            addQueryParameter("api_key", apiKey)
            addQueryParameter("language", "en-US")
            addQueryParameter("page", page.toString())
        }.build()
        return parseMediaPage(client.get(url))
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val types = if (preferences.latestPref == "movie") listOf("movie", "tv") else listOf("tv", "movie")

        val results = types.parallelMap { mediaType ->
            runCatching {
                latestUpdatesParse(client.get(latestUpdatesUrl(page, mediaType)))
            }
        }
        val animePages = results.mapNotNull { it.getOrNull() }
        if (animePages.isEmpty()) {
            results.first().exceptionOrNull()?.let { throw it }
        }
        return animePages.let { animePages ->
            val animes = animePages.flatMap { it.animes }
            val hasNextPage = animePages.any { it.hasNextPage }
            AnimesPage(animes, hasNextPage)
        }
    }

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

    private fun latestUpdatesUrl(page: Int, mediaType: String): HttpUrl {
        val date = dateFormat.format(Date())
        return apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("discover")
            addPathSegment(mediaType)
            addQueryParameter("api_key", apiKey)
            addQueryParameter("language", "en-US")
            addQueryParameter("sort_by", "primary_release_date.desc")
            addQueryParameter("page", page.toString())
            addQueryParameter("vote_count.gte", "50")
            addQueryParameter("primary_release_date.lte", date)
        }.build()
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseMediaPage(response)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val types = if (preferences.latestPref == "movie") listOf("movie", "tv") else listOf("tv", "movie")

            val pageDtos = types.parallelMapNotNull { mediaType ->
                runCatching {
                    client.get(searchAnimeUrl(page, query, mediaType)).parseAs<PageDto<MediaItemDto>>()
                }.getOrNull()
            }

            // Combine, sort by popularity, then convert to SAnime
            val animes = pageDtos.flatMap { it.results }
                .sortedByDescending { it.popularity ?: 0.0 }
                .map { it.toSAnime() }

            val hasNextPage = pageDtos.any { it.page < it.totalPages }

            return AnimesPage(animes, hasNextPage)
        } else {
            return parseMediaPage(client.get(filterSearchUrl(page, filters)))
        }
    }

    private fun searchAnimeUrl(page: Int, query: String, mediaType: String): HttpUrl = apiUrl.toHttpUrl().newBuilder().apply {
        addPathSegment("search")
        addPathSegment(mediaType)
        addQueryParameter("api_key", apiKey)
        addQueryParameter("language", "en-US")
        addQueryParameter("page", page.toString())
        addQueryParameter("query", query)
    }.build()

    private fun filterSearchUrl(page: Int, filters: AnimeFilterList): HttpUrl {
        val type = filters.firstInstanceOrNull<Filters.TypeFilter>()?.state?.let {
            if (it == 0) "movie" else "tv"
        } ?: "movie"
        val sortFilter = filters.firstInstance<Filters.SortFilter>()
        val sortBy = sortFilter.state?.run {
            when (index) {
                0 -> "popularity"
                1 -> "vote_average"
                else -> if (type == "movie") "primary_release_date" else "first_air_date"
            } + if (ascending) ".asc" else ".desc"
        } ?: "popularity.desc"

        val genreMap = if (type == "movie") Filters.MOVIE_GENRE_MAP else Filters.TV_GENRE_MAP
        val genres = filters.firstInstance<Filters.GenreFilter>()
            .state.filter { it.state }.mapNotNull { genreMap[it.name] }.joinToString(",")

        val providers = filters.firstInstanceOrNull<Filters.WatchProviderFilter>()
            ?.state
            ?.filter { it.state }
            ?.joinToString("|") { it.id }
            .orEmpty()

        return apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("discover")
            addPathSegment(type)
            addQueryParameter("api_key", apiKey)
            addQueryParameter("sort_by", sortBy)
            addQueryParameter("language", "en-US")
            addQueryParameter("page", page.toString())
            if (genres.isNotBlank()) addQueryParameter("with_genres", genres)
            if (providers.isNotBlank()) {
                addQueryParameter("with_watch_providers", providers)
                addQueryParameter("watch_region", "US")
            }
        }.build()
    }

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ============================== Details ===============================

    override fun getAnimeUrl(anime: SAnime): String = baseUrl + anime.url

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val (type, id) = animeUrlToId(anime)
        val response = client.get(animeDetailsUrl(type, id))

        return try {
            if (type == "movie") movieDetailsParse(response) else tvDetailsParse(response)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Exception("Failed to parse details. The API might have returned an error page.", e)
        }
    }
    private fun animeUrlToId(anime: SAnime): Pair<String, String> = animeUrlRegex.find(anime.url)?.let { matchResult ->
        val type = matchResult.groupValues[1]
        val rawId = matchResult.groupValues[2]
        type to rawId
    } ?: throw IllegalArgumentException("Invalid anime URL: ${anime.url}")

    private fun animeDetailsUrl(type: String, id: String): HttpUrl = apiUrl.toHttpUrl().newBuilder().apply {
        addPathSegment(type)
        addPathSegment(id)
        addQueryParameter("api_key", apiKey)
        addQueryParameter("append_to_response", "external_ids")
    }.build()
    private fun movieDetailsParse(response: Response): SAnime = response.parseAs<MovieDetailDto>().toSAnime()

    private fun tvDetailsParse(response: Response): SAnime = response.parseAs<TvDetailDto>().toSAnime()

    // ========================== Related Titles ============================

    override suspend fun getRelatedAnimeList(
        anime: SAnime,
        exceptionHandler: (Throwable) -> Unit,
        pushResults: suspend (relatedAnime: Pair<String, List<SAnime>>, completed: Boolean) -> Unit,
    ) {
        try {
            val animes = client.get(relatedAnimeUrl(anime))
                .parseAs<PageDto<MediaItemDto>>()
                .results
                .map { it.toSAnime() }
            pushResults("Related" to animes, true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            exceptionHandler(e)
        }
    }

    private fun relatedAnimeUrl(anime: SAnime): HttpUrl {
        val (type, id) = animeUrlToId(anime)
        return apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegment(type)
            addPathSegment(id)
            addPathSegment("recommendations")
            addQueryParameter("api_key", apiKey)
            addQueryParameter("page", "1")
        }.build()
    }

    // ============================== Episodes ==============================
    @Serializable
    private class EpisodeData(
        val title: String,
        val year: String,
        val tmdbId: String,
        val imdbId: String? = null,
        val season: String? = null,
        val episode: String? = null,
        val type: String,
    )

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val (type, tmdbId) = animeUrlToId(anime)
        val response = client.get(animeDetailsUrl(type, tmdbId))
        return if (type == "tv") {
            val tv = response.parseAs<TvDetailDto>()
            tv.seasons
                .filter { it.seasonNumber > 0 }
                .parallelCatchingFlatMap { season ->
                    val seasonUrl = "$apiUrl/tv/${tv.id}/season/${season.seasonNumber}".toHttpUrl()
                        .newBuilder()
                        .addQueryParameter("api_key", apiKey)
                        .build()
                    val seasonDetail = client.get(seasonUrl).parseAs<TvSeasonDetailDto>()
                    seasonDetail.episodes.map { episode ->
                        val extraData = EpisodeData(
                            title = tv.name,
                            year = tv.firstAirDate?.take(4) ?: "",
                            tmdbId = tv.id.toString(),
                            imdbId = tv.externalIds?.imdbId,
                            season = season.seasonNumber.toString(),
                            episode = episode.episodeNumber.toString(),
                            type = "tv",
                        )
                        val extraDataEncoded = jsonInstance.encodeToString(extraData)
                        SEpisode.create().apply {
                            name = "S${season.seasonNumber} E${episode.episodeNumber} - ${episode.name}"
                            episode_number = episode.episodeNumber.toFloat()
                            scanlator = "Season ${season.seasonNumber}"
                            date_upload = dateFormat.tryParse(episode.airDate)
                            url = "tv/$tmdbId/${season.seasonNumber}/${episode.episodeNumber}#$extraDataEncoded"
                        }
                    }
                }
                .sortedWith(
                    compareByDescending<SEpisode> { it.scanlator?.substringAfter(" ")?.toIntOrNull() }
                        .thenByDescending { it.episode_number },
                )
        } else {
            val movie = response.parseAs<MovieDetailDto>()
            val extraData = EpisodeData(
                title = movie.title,
                year = movie.releaseDate?.take(4) ?: "",
                tmdbId = movie.id.toString(),
                imdbId = movie.externalIds?.imdbId,
                type = "movie",
            )
            val extraDataEncoded = jsonInstance.encodeToString(extraData)
            listOf(
                SEpisode.create().apply {
                    name = "Movie"
                    episode_number = 1.0f
                    date_upload = dateFormat.tryParse(movie.releaseDate)
                    url = "movie/$tmdbId#$extraDataEncoded"
                },
            )
        }
    }
    private fun buildApiHeaders(): Headers = headers.newBuilder()
        .set("Content-Type", "application/json")
        .set("Accept", "*/*")
        .set("Accept-Language", "en-US,en;q=0.9")
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")
        .set("Sec-Fetch-Dest", "empty")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Site", "same-origin")
        .build()

    private fun buildStreamHeaders(): Headers = headers.newBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)
        .add("Accept", "*/*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("User-Agent", DEFAULT_USER_AGENT)
        .build()

    // ============================ Video Links =============================
    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        hoster.videoList?.takeIf { it.isNotEmpty() }?.let {
            mappleLog("video-list: model-cache-hit server=${hoster.hosterName} videos=${it.size}")
            return it.sortVideos()
        }
        val episodeData = if (hoster.internalData.startsWith(EMBED_PREFIX)) {
            customJson.decodeFromString<EmbedInternalData>(hoster.internalData.removePrefix(EMBED_PREFIX)).episodeData
        } else {
            jsonInstance.decodeFromString<HosterInternalData>(hoster.internalData).episodeData
        }
        val preload = synchronized(preloadLock) { hosterPreloads[hoster.internalData] }
        val startedAt = System.nanoTime()
        val primaryVideos = try {
            if (preload == null) {
                mappleLog("video-list: preload-missing server=${hoster.hosterName}; resolving on demand")
                if (hoster.internalData.startsWith(EMBED_PREFIX)) {
                    resolveHosterVideos(hoster)
                } else {
                    val preparation = getOrCreateServerOnePreparation(episodeData)
                    resolveHosterVideos(hoster, preparation.subtitles, preparation.tokens)
                }
            } else {
                mappleLog("video-list: awaiting-preload server=${hoster.hosterName} completed=${preload.isCompleted} cancelled=${preload.isCancelled}")
                preload.await()
            }
        } catch (e: CancellationException) {
            mappleLog("video-list: await-cancelled server=${hoster.hosterName} waitMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            throw e
        } catch (e: Exception) {
            mappleLog("video-list: primary-failed server=${hoster.hosterName} type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            emptyList()
        }
        if (primaryVideos.isNotEmpty()) return primaryVideos.sortVideos()

        val alternatives = buildFallbackHosters(episodeData)
        if (alternatives.firstOrNull()?.internalData != hoster.internalData) {
            mappleLog("video-list: failover-skipped server=${hoster.hosterName} reason=not-first-choice")
            return emptyList()
        }

        val remaining = alternatives.drop(1)
        val orderedFallbacks = if (serverNumber(hoster.hosterName) == 1) {
            remaining.filter { serverNumber(it.hosterName) == 1 }.take(2) +
                remaining.filter { serverNumber(it.hosterName) != 1 }
        } else {
            remaining.filter { serverNumber(it.hosterName) != 1 } +
                remaining.filter { serverNumber(it.hosterName) == 1 }
        }
        for (fallback in orderedFallbacks.take(MAX_AUTO_FALLBACKS)) {
            currentCoroutineContext().ensureActive()
            mappleLog("video-list: failover-attempt from=${hoster.hosterName} to=${fallback.hosterName}")
            val videos = try {
                if (fallback.internalData.startsWith(EMBED_PREFIX)) {
                    resolveHosterVideos(fallback)
                } else {
                    val preparation = getOrCreateServerOnePreparation(episodeData)
                    resolveHosterVideos(fallback, preparation.subtitles, preparation.tokens)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("video-list: failover-failed server=${fallback.hosterName} type=${e::class.simpleName} message=${diagnosticError(e.message)}")
                emptyList()
            }
            if (videos.isNotEmpty()) {
                mappleLog("video-list: failover-success selected=${fallback.hosterName} videos=${videos.size}")
                return videos.sortVideos()
            }
        }
        mappleLog("video-list: failover-exhausted firstChoice=${hoster.hosterName} attempted=${orderedFallbacks.take(MAX_AUTO_FALLBACKS).map { it.hosterName }}")
        return emptyList()
    }

    private suspend fun getOrCreateServerOnePreparation(episodeData: EpisodeData): ServerOnePreparation {
        val deferred = synchronized(preloadLock) {
            serverOnePreparation ?: preloadScope.async {
                val startedAt = System.nanoTime()
                mappleLog("preload: shared-server1-preparation-start episode=${episodeData.tmdbId}")
                val tokens = try {
                    getPlaybackToken(episodeData, getRequestToken())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mappleLog("preload: shared-server1-token-failed type=${e::class.simpleName} message=${diagnosticError(e.message)}")
                    null
                }
                val subtitles = getSubtitles(episodeData)
                mappleLog("preload: shared-server1-preparation-finish episode=${episodeData.tmdbId} tokensReady=${tokens != null} subtitles=${subtitles.size} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
                ServerOnePreparation(tokens, subtitles)
            }.also { serverOnePreparation = it }
        }
        return deferred.await()
    }

    private fun buildFallbackHosters(episodeData: EpisodeData): List<Hoster> {
        val enabled = preferences.hostersPref
        val playbackPreferenceKey = listOf(preferences.qualityPref, preferences.subLangPref, preferences.subLimitPref).joinToString("|")
        return buildList {
            HOSTERS.filter { it.name in enabled }.forEach { entry ->
                add(Hoster(entry.name, jsonInstance.encodeToString(HosterInternalData(entry.key, "", "", episodeData, playbackPreferenceKey))))
            }
            EMBED_SERVERS.filter { it.name in enabled }.forEach { server ->
                add(Hoster(server.name, EMBED_PREFIX + customJson.encodeToString(EmbedInternalData(embedUrl(server.baseUrl, episodeData), episodeData, playbackPreferenceKey))))
            }
        }.sortedWith(
            compareBy<Hoster> { it.hosterName != preferences.serverPref }
                .thenBy { serverNumber(it.hosterName) },
        )
    }

    private suspend fun resolveHosterVideos(
        hoster: Hoster,
        serverOneSubtitles: List<Track>? = null,
        serverOneTokens: Pair<String, String>? = null,
    ): List<Video> {
        val isEmbed = hoster.internalData.startsWith(EMBED_PREFIX)
        if (isEmbed) {
            val waitStarted = System.nanoTime()
            mappleLog("resolver: semaphore-wait server=${hoster.hosterName} kind=embed")
            return hosterResolveSemaphore.withPermit {
                mappleLog("resolver: semaphore-acquired server=${hoster.hosterName} waitMs=${(System.nanoTime() - waitStarted) / 1_000_000}")
                resolveVideoList(hoster)
            }
        }

        // Acquire the Server 1-specific permit first. Waiting for it must not occupy a shared
        // resolver slot needed by embed providers.
        val serverWait = System.nanoTime()
        return serverOneResolveSemaphore.withPermit {
            mappleLog("resolver: server1-semaphore-acquired server=${hoster.hosterName} waitMs=${(System.nanoTime() - serverWait) / 1_000_000}")
            val waitStarted = System.nanoTime()
            mappleLog("resolver: semaphore-wait server=${hoster.hosterName} kind=api")
            hosterResolveSemaphore.withPermit {
                mappleLog("resolver: semaphore-acquired server=${hoster.hosterName} waitMs=${(System.nanoTime() - waitStarted) / 1_000_000}")
                resolveVideoList(hoster, serverOneSubtitles, serverOneTokens)
            }
        }
    }

    private suspend fun resolveVideoList(
        hoster: Hoster,
        serverOneSubtitles: List<Track>? = null,
        serverOneTokens: Pair<String, String>? = null,
    ): List<Video> {
        val startedAt = System.nanoTime()
        mappleLog("video: resolve-start server=${hoster.hosterName} internalType=${if (hoster.internalData.startsWith(EMBED_PREFIX)) "embed" else "mapple-api"}")
        return try {
            val videos = if (hoster.internalData.startsWith(EMBED_PREFIX)) {
                getEmbedVideos(hoster)
            } else {
                var data = jsonInstance.decodeFromString<HosterInternalData>(hoster.internalData)
                if (data.requestToken.isBlank() || data.playbackToken.isBlank()) {
                    mappleLog("video: server1-token-state server=${hoster.hosterName} sharedTokens=${serverOneTokens != null} requestTokenPresent=${data.requestToken.isNotBlank()} playbackTokenPresent=${data.playbackToken.isNotBlank()}")
                    val tokens = serverOneTokens ?: run {
                        val tokenStarted = System.nanoTime()
                        val tokens = getPlaybackToken(data.episodeData, getRequestToken())
                        mappleLog("video: token-refresh-complete server=${hoster.hosterName} elapsedMs=${(System.nanoTime() - tokenStarted) / 1_000_000}")
                        tokens
                    }
                    data = data.copy(requestToken = tokens.first, playbackToken = tokens.second)
                }
                val apiHeaders = buildApiHeaders()
                val streamHeaders = buildStreamHeaders()
                val streamUrl = resolveStreamUrl(data, apiHeaders, streamHeaders)
                if (streamUrl.isNullOrBlank()) {
                    mappleLog("video: no stream URL server=${hoster.hosterName}")
                    emptyList()
                } else {
                    mappleLog("video: stream URL resolved server=${hoster.hosterName} url=${diagnosticUrl(streamUrl)}")
                    val subtitles = serverOneSubtitles ?: getSubtitles(data.episodeData)
                    extractVideos(hoster, streamUrl, streamHeaders, subtitles)
                }
            }
            currentCoroutineContext().ensureActive()
            val sortedVideos = videos.sortVideos()
            mappleLog("video: resolve-finish server=${hoster.hosterName} rawVideos=${videos.size} sortedVideos=${sortedVideos.size} qualities=${sortedVideos.map { it.videoTitle }.take(12)} elapsed=${(System.nanoTime() - startedAt) / 1_000_000}ms")
            if (sortedVideos.isEmpty()) mappleLog("video: EMPTY result server=${hoster.hosterName}")
            sortedVideos
        } catch (e: CancellationException) {
            mappleLog("video: cancelled server=${hoster.hosterName} elapsed=${(System.nanoTime() - startedAt) / 1_000_000}ms")
            throw e
        } catch (e: Exception) {
            mappleLog("video: FAILED server=${hoster.hosterName} type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsed=${(System.nanoTime() - startedAt) / 1_000_000}ms")
            mappleLogError("video: stack server=${hoster.hosterName}", e)
            throw e
        }
    }

    private suspend fun resolveStreamUrl(
        data: HosterInternalData,
        apiHeaders: Headers,
        streamHeaders: Headers,
    ): String? {
        var activeData = data
        val siteOrigin = baseUrl.toHttpUrl()

        repeat(2) { attempt ->
            val encryptStartedAt = System.nanoTime()
            mappleLog("api: encrypt-start serverKey=${activeData.hosterKey} endpoint=${diagnosticUrl("$baseUrl/api/encrypt")} mediaType=${activeData.episodeData.type} mediaId=${activeData.episodeData.tmdbId}")
            val encryptResult = try {
                credentialClient.post(
                    "$baseUrl/api/encrypt",
                    apiHeaders,
                    EncryptRequest(
                        data = EncryptPayload(
                            mediaId = activeData.episodeData.tmdbId.toInt(),
                            mediaType = activeData.episodeData.type,
                            tvSlug = activeData.episodeData.tvSlug,
                            source = activeData.hosterKey,
                        ),
                        endpoint = "stream-encrypted",
                        requestToken = activeData.requestToken,
                    ).toJsonRequestBody(customJson),
                    ensureSuccess = false,
                ).use { response ->
                    if (!response.isSuccessful) {
                        mappleLog("api: encrypt-http-failure serverKey=${activeData.hosterKey} status=${response.code} message=${diagnosticError(response.message)} elapsedMs=${(System.nanoTime() - encryptStartedAt) / 1_000_000}")
                        if (response.code == 401 || response.code == 403) {
                            invalidateSessionToken(activeData.requestToken)
                            null
                        } else {
                            return null
                        }
                    } else {
                        response.parseAs<EncryptResponse>()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("api: encrypt-exception serverKey=${activeData.hosterKey} type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - encryptStartedAt) / 1_000_000}")
                mappleLogError("api: encrypt-stack serverKey=${activeData.hosterKey}", e)
                return null
            }

            if (encryptResult == null) {
                if (attempt == 0) {
                    mappleLog("api: auth-rejected endpoint=encrypt; refreshing session once")
                    activeData = refreshSessionTokens(activeData)
                    return@repeat
                }
                return null
            }

            // The encrypted URL receives session credentials, so it must remain on Mapple's
            // exact origin. Never append tokens to an absolute URL supplied by another host.
            val resolvedEncryptUrl = siteOrigin.resolve(encryptResult.url) ?: return null
            if (resolvedEncryptUrl.scheme != siteOrigin.scheme ||
                resolvedEncryptUrl.host != siteOrigin.host ||
                resolvedEncryptUrl.port != siteOrigin.port
            ) {
                mappleLog("api: encrypt-url-rejected reason=off-origin url=${diagnosticUrl(resolvedEncryptUrl.toString())}")
                return null
            }

            val streamRequestUrl = resolvedEncryptUrl.newBuilder()
                .addQueryParameter("requestToken", activeData.requestToken)
                .addQueryParameter("token", activeData.playbackToken)
                .build()
            val streamStarted = System.nanoTime()
            val streamResponse = try {
                credentialClient.get(streamRequestUrl, streamHeaders, ensureSuccess = false).use { response ->
                    if (!response.isSuccessful) {
                        mappleLog("api: stream-http-failure serverKey=${activeData.hosterKey} status=${response.code} message=${diagnosticError(response.message)} elapsedMs=${(System.nanoTime() - streamStarted) / 1_000_000}")
                        if (response.code == 401 || response.code == 403) {
                            invalidateSessionToken(activeData.requestToken)
                            null
                        } else {
                            return null
                        }
                    } else {
                        response.parseAs<StreamEncryptedResponse>()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("api: stream-exception serverKey=${activeData.hosterKey} type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - streamStarted) / 1_000_000}")
                mappleLogError("api: stream-stack serverKey=${activeData.hosterKey}", e)
                return null
            }

            if (streamResponse == null) {
                if (attempt == 0) {
                    mappleLog("api: auth-rejected endpoint=stream; refreshing session once")
                    activeData = refreshSessionTokens(activeData)
                    return@repeat
                }
                return null
            }
            if (!streamResponse.success || streamResponse.data == null) {
                mappleLog("stream rejected serverKey=${activeData.hosterKey} success=${streamResponse.success} hasData=${streamResponse.data != null}")
                return null
            }

            val rawStreamUrl = streamResponse.data.streamUrl.takeIf(String::isNotBlank) ?: run {
                mappleLog("api: stream-url-rejected reason=blank")
                return null
            }
            val resolvedStreamUrl = siteOrigin.resolve(rawStreamUrl) ?: return null
            if (!isSafePublicHttpUrl(resolvedStreamUrl.toString())) {
                mappleLog("api: stream-url-rejected reason=non-public-or-invalid url=${diagnosticUrl(resolvedStreamUrl.toString())}")
                return null
            }
            return resolvedStreamUrl.toString()
        }
        return null
    }

    private suspend fun refreshSessionTokens(data: HosterInternalData): HosterInternalData {
        invalidateSessionToken(data.requestToken)
        val (requestToken, playbackToken) = getPlaybackToken(data.episodeData, getRequestToken())
        return data.copy(requestToken = requestToken, playbackToken = playbackToken)
    }

    private suspend fun invalidateSessionToken(rejectedToken: String) {
        sessionMutex.withLock {
            if (cachedSessionToken == rejectedToken) {
                cachedSessionToken = null
                cachedSessionExpiry = 0L
                mappleLog("session: invalidated rejected cached token")
            }
        }
    }

    private fun extractVideos(
        hoster: Hoster,
        streamUrl: String,
        streamHeaders: Headers,
        subtitles: List<Track>,
    ): List<Video> {
        val variants = playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
            subtitleList = subtitles,
            masterHeaders = streamHeaders,
            videoHeaders = streamHeaders,
        )
        // Keep the master playlist as an adaptive option. MPV can start with a
        // conservative rendition and move up when bandwidth allows, without
        // waiting for a separate quality switch from the app.
        val adaptive = Video(
            videoUrl = streamUrl,
            videoTitle = "${hoster.hosterName} - Auto (adaptive)",
            headers = streamHeaders,
            subtitleTracks = subtitles,
        )
        return if (variants.any { it.videoUrl == streamUrl }) variants else listOf(adaptive) + variants
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val episodeData = jsonInstance.decodeFromString<EpisodeData>(episode.url.substringAfter('#', ""))
        val enabled = preferences.hostersPref
        val playbackPreferenceKey = listOf(
            preferences.qualityPref,
            preferences.subLangPref,
            preferences.subLimitPref,
        ).joinToString("|")
        mappleLog("config: enabledServers=${enabled.sorted()} preferredServer=${preferences.serverPref} quality=${preferences.qualityPref} subtitleLanguage=${preferences.subLangPref} subtitleLimit=${preferences.subLimitPref}")
        mappleLog("hosters: request episode=${episodeData.tmdbId} type=${episodeData.type} season=${episodeData.season ?: "-"} episodeNumber=${episodeData.episode ?: "-"} enabledCount=${enabled.size} enabled=${enabled.sorted()}")
        val orderedHosters = buildList {
            HOSTERS.filter { it.name in enabled }.forEach { entry ->
                add(
                    Hoster(
                        hosterName = entry.name,
                        internalData = jsonInstance.encodeToString(
                            HosterInternalData(entry.key, "", "", episodeData, playbackPreferenceKey),
                        ),
                    ),
                )
            }
            EMBED_SERVERS.filter { it.name in enabled }.forEach { server ->
                add(
                    Hoster(
                        hosterName = server.name,
                        internalData = EMBED_PREFIX + customJson.encodeToString(
                            EmbedInternalData(embedUrl(server.baseUrl, episodeData), episodeData, playbackPreferenceKey),
                        ),
                    ),
                )
            }
        }.sortedWith(
            compareBy<Hoster> { it.hosterName != preferences.serverPref }
                .thenBy { serverNumber(it.hosterName) },
        )

        // Only the preferred server is preloaded. Other servers remain selectable and resolve
        // on demand, so opening the hoster list does not disclose viewing activity to every provider.
        val selectedHosters = orderedHosters.take(1)
        val preloadKey = listOf(
            episode.url,
            preferences.qualityPref,
            preferences.subLangPref,
            preferences.subLimitPref,
            preferences.serverPref,
        ).joinToString("|")

        synchronized(preloadLock) {
            if (activePreloadKey != preloadKey) {
                mappleLog("preload: selection-change old=${activePreloadKey?.substringBefore('|')?.substringAfter('#')?.take(80) ?: "none"} new=${episodeData.tmdbId}:${episodeData.type}:${episodeData.tvSlug} cancellingJobs=${hosterPreloads.size}")
                hosterPreloads.values.forEach { it.cancel() }
                serverOnePreparation?.cancel()
                hosterPreloads.clear()
                serverOnePreparation = null
                activePreloadKey = preloadKey
            }

            val hasServerOne = selectedHosters.any { !it.internalData.startsWith(EMBED_PREFIX) }
            val preparation = if (hasServerOne) {
                serverOnePreparation ?: preloadScope.async {
                    val preparationStarted = System.nanoTime()
                    mappleLog("preload: server1-preparation-start episode=${episodeData.tmdbId}")
                    val tokens = try {
                        getPlaybackToken(episodeData, getRequestToken())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        mappleLog("hoster preload: Server 1 token setup failed: ${diagnosticError(e.message)}")
                        mappleLogError("preload: server1-preparation-stack", e)
                        null
                    }
                    val subtitles = getSubtitles(episodeData)
                    mappleLog("preload: server1-preparation-finish episode=${episodeData.tmdbId} tokensReady=${tokens != null} subtitles=${subtitles.size} elapsedMs=${(System.nanoTime() - preparationStarted) / 1_000_000}")
                    ServerOnePreparation(tokens, subtitles)
                }.also { serverOnePreparation = it }
            } else {
                null
            }

            selectedHosters.forEach { hoster ->
                if (hosterPreloads[hoster.internalData] == null) {
                    mappleLog("preload: schedule preferred server=${hoster.hosterName}")
                    val preloadRef = AtomicReference<Deferred<List<Video>>?>()
                    val preload = preloadScope.async(start = CoroutineStart.LAZY) {
                        val jobStarted = System.nanoTime()
                        mappleLog("preload: job-start server=${hoster.hosterName}")
                        try {
                            val videos = if (hoster.internalData.startsWith(EMBED_PREFIX)) {
                                resolveHosterVideos(hoster)
                            } else {
                                val shared = preparation?.await()
                                mappleLog("preload: server1-dependencies-ready server=${hoster.hosterName} subtitles=${shared?.subtitles?.size ?: 0} tokensReady=${shared?.tokens != null}")
                                resolveHosterVideos(hoster, shared?.subtitles, shared?.tokens)
                            }
                            mappleLog("preload: job-finish server=${hoster.hosterName} videos=${videos.size} elapsedMs=${(System.nanoTime() - jobStarted) / 1_000_000}")
                            if (videos.isEmpty()) {
                                synchronized(preloadLock) {
                                    if (hosterPreloads[hoster.internalData] === preloadRef.get()) {
                                        hosterPreloads.remove(hoster.internalData)
                                    }
                                }
                                mappleLog("preload: empty-result-evicted server=${hoster.hosterName}")
                            }
                            videos
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            mappleLog(
                                "hoster preload failed server=${hoster.hosterName} " +
                                    "type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - jobStarted) / 1_000_000}",
                            )
                            mappleLogError("preload: job-stack server=${hoster.hosterName}", e)
                            synchronized(preloadLock) {
                                if (hosterPreloads[hoster.internalData] === preloadRef.get()) {
                                    hosterPreloads.remove(hoster.internalData)
                                }
                            }
                            throw e
                        }
                    }
                    preloadRef.set(preload)
                    hosterPreloads[hoster.internalData] = preload
                    preload.start()
                }
            }
        }

        // Do not wait for network resolution here. Anikku can render the server list immediately;
        // getVideoList() waits only for the selected server's already-running preload.
        mappleLog("hosters: returned count=${orderedHosters.size} names=${orderedHosters.map { it.hosterName }} preloaded=${selectedHosters.map { it.hosterName }} activeJobs=${synchronized(preloadLock) { hosterPreloads.size }}")
        return orderedHosters
    }

    private fun embedUrl(playerBase: String, data: EpisodeData): String {
        val url = if (data.type == "movie") {
            "${playerBase}movie/${data.tmdbId}"
        } else {
            "${playerBase}tv/${data.tmdbId}/${data.season ?: "1"}/${data.episode ?: "1"}"
        }
        // Match Mapple's current Server 2 iframe configuration, including its selected Alfa lane.
        if (playerBase.toHttpUrl().host != "www.vidfast.pro") return url
        return url.toHttpUrl().newBuilder()
            .addQueryParameter("autoplay", "true")
            .addQueryParameter("autoNext", "true")
            .addQueryParameter("theme", "4f46e5")
            .addQueryParameter("server", "alfa")
            .addQueryParameter("progress", "0")
            .build()
            .toString()
    }

    private suspend fun getVideasyVideos(
        hoster: Hoster,
        embedUrl: String,
        episodeData: EpisodeData,
    ): List<Video> {
        val embedOrigin = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val profiles = VIDEASY_BACKEND_PROFILES
        val results = mutableListOf<Video>()
        val seedByApi = mutableMapOf<String, String?>()

        for (profile in profiles) {
            currentCoroutineContext().ensureActive()
            val apiOrigin = profile.playerOrigin ?: embedOrigin
            val apiHeaders = headers.newBuilder()
                .set("Referer", "$apiOrigin/")
                .set("Origin", apiOrigin)
                .set("Accept", "application/json, text/plain, */*")
                .set("Accept-Language", "en-US,en;q=0.9")
                .set("Sec-Fetch-Dest", "empty")
                .set("Sec-Fetch-Mode", "cors")
                .set("Sec-Fetch-Site", "cross-site")
                .build()

            val seed = if (seedByApi.containsKey(profile.apiBase)) {
                seedByApi[profile.apiBase]
            } else {
                val seedStarted = System.nanoTime()
                val fetchedSeed = try {
                    protectedApiClient.get(
                        "${profile.apiBase}/seed?mediaId=${episodeData.tmdbId}",
                        apiHeaders,
                    ).use { response ->
                        mappleLog("videasy: seed-response backend=${profile.backend} status=${response.code} contentType=${response.header("Content-Type")} contentLength=${response.body?.contentLength()}")
                        if (!response.isSuccessful) {
                            throw IOException("Videasy seed endpoint returned HTTP ${response.code}")
                        }
                        response.parseAs<VideasySeedDto>().seed.takeIf(String::isNotBlank)
                            ?: throw IOException("Videasy seed endpoint returned an empty seed")
                    }.also {
                        mappleLog("videasy: seed-success backend=${profile.backend} elapsedMs=${(System.nanoTime() - seedStarted) / 1_000_000}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mappleLog("videasy: seed-failed backend=${profile.backend} api=${profile.apiBase} type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - seedStarted) / 1_000_000}")
                    null
                }
                seedByApi[profile.apiBase] = fetchedSeed
                fetchedSeed
            } ?: continue

            val backendStarted = System.nanoTime()
            mappleLog("videasy: backend-start backend=${profile.backend} api=${profile.apiBase} mediaId=${episodeData.tmdbId}")
            try {
                val url = profile.apiBase.toHttpUrl().newBuilder().apply {
                    addPathSegment(profile.backend)
                    addPathSegment(profile.sourcesPath)
                    addEncodedQueryParameter("title", doubleEncode(episodeData.title))
                    addQueryParameter("mediaType", episodeData.type)
                    addQueryParameter("year", episodeData.year)
                    if (episodeData.type == "tv") {
                        addQueryParameter("episodeId", episodeData.episode.orEmpty())
                        addQueryParameter("seasonId", episodeData.season.orEmpty())
                    }
                    addQueryParameter("tmdbId", episodeData.tmdbId)
                    episodeData.imdbId?.takeIf(String::isNotBlank)?.let {
                        addQueryParameter("imdbId", it)
                    }
                    addQueryParameter("enc", "2")
                    addQueryParameter("seed", seed)
                }.build()
                mappleLog("videasy: sources-request backend=${profile.backend} url=${diagnosticUrl(url.toString())}")
                val encrypted = protectedApiClient.get(url, apiHeaders).use { response ->
                    mappleLog("videasy: sources-response backend=${profile.backend} status=${response.code} contentType=${response.header("Content-Type")} contentLength=${response.body?.contentLength()}")
                    if (!response.isSuccessful) {
                        throw IOException("Videasy sources endpoint returned HTTP ${response.code}")
                    }
                    response.body?.string().orEmpty()
                }
                if (encrypted.isBlank()) {
                    mappleLog("videasy: empty-encrypted-payload backend=${profile.backend}")
                    continue
                }

                val decryptionBody = VideasyDecryptionRequest(
                    text = encrypted,
                    id = episodeData.tmdbId,
                    seed = seed,
                ).toJsonRequestBody(customJson)
                val decryptStarted = System.nanoTime()
                val decrypted = protectedApiClient.post(VIDEASY_DECRYPTION_URL, headers, decryptionBody)
                    .use { response ->
                        if (!response.isSuccessful) {
                            throw IOException("Videasy decryption returned HTTP ${response.code}")
                        }
                        response.parseAs<VideasyDecryptionDto>().result
                    }
                mappleLog("videasy: decrypt-success backend=${profile.backend} sources=${decrypted.sources?.size ?: 0} streams=${decrypted.streams?.size ?: 0} legacyUrl=${!decrypted.url.isNullOrBlank()} subtitles=${decrypted.subtitles.size} elapsedMs=${(System.nanoTime() - decryptStarted) / 1_000_000}")

                val subtitles = decrypted.subtitles.mapNotNull { subtitle ->
                    val subtitleUrl = subtitle.url?.takeIf { it.isNotBlank() && isSafePublicHttpUrl(it) }
                        ?: return@mapNotNull null
                    Track(subtitleUrl, subtitle.language?.takeIf(String::isNotBlank) ?: "Unknown")
                }.distinctBy { it.url }
                val streamHeaders = headers.newBuilder()
                    .set("Referer", "$apiOrigin/")
                    .set("Origin", apiOrigin)
                    .set("Accept", "*/*")
                    .build()
                val sources = buildList {
                    decrypted.sources.orEmpty().forEach { add(it.url to (it.quality ?: "Auto")) }
                    decrypted.streams.orEmpty().forEach { (quality, streamUrl) -> add(streamUrl to quality) }
                    decrypted.url?.let { add(it to "Auto") }
                }.distinctBy { it.first }

                for ((streamUrl, quality) in sources) {
                    currentCoroutineContext().ensureActive()
                    if (!isSafePublicHttpUrl(streamUrl)) {
                        mappleLog("videasy: source-skipped backend=${profile.backend} reason=non-public-or-invalid-url url=${diagnosticUrl(streamUrl)}")
                        continue
                    }
                    val label = { resolvedQuality: String -> "${hoster.hosterName} - ${profile.backend} - $resolvedQuality" }
                    val streamPath = streamUrl.substringBefore('?').lowercase()
                    if (streamPath.endsWith(".mp4") || streamPath.endsWith(".m4v")) {
                        if (!probeDirectMedia(streamUrl, streamHeaders, hoster.hosterName)) {
                            mappleLog("videasy: source-skipped backend=${profile.backend} quality=$quality reason=failed-direct-media-probe url=${diagnosticUrl(streamUrl)}")
                            continue
                        }
                        results += Video(
                            videoUrl = streamUrl,
                            videoTitle = label(quality),
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        )
                        continue
                    }

                    val manifestType = readManifestType(streamUrl, streamHeaders, hoster.hosterName)
                    val expanded = when (manifestType) {
                        ManifestType.HLS -> playlistUtils.extractFromHls(
                            playlistUrl = streamUrl,
                            referer = "$apiOrigin/",
                            videoNameGen = label,
                            subtitleList = subtitles,
                            masterHeaders = streamHeaders,
                            videoHeaders = streamHeaders,
                        )
                        ManifestType.DASH -> playlistUtils.extractFromDash(
                            mpdUrl = streamUrl,
                            videoNameGen = label,
                            mpdHeaders = streamHeaders,
                            videoHeaders = streamHeaders,
                            referer = "$apiOrigin/",
                            subtitleList = subtitles,
                        )
                        null -> emptyList()
                    }
                    if (manifestType != null) {
                        results += Video(
                            videoUrl = streamUrl,
                            videoTitle = label("Auto (adaptive)"),
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        )
                        val usableExpanded = expanded.filter { isSafePublicHttpUrl(it.videoUrl) }
                        if (usableExpanded.size != expanded.size) {
                            mappleLog("videasy: variants-filtered backend=${profile.backend} rejected=${expanded.size - usableExpanded.size}")
                        }
                        results += usableExpanded
                    } else {
                        mappleLog("videasy: source-skipped backend=${profile.backend} quality=$quality reason=unrecognized-or-unavailable-media")
                    }
                }
                mappleLog("videasy: backend-finish backend=${profile.backend} sources=${sources.size} cumulativeVideos=${results.size} elapsedMs=${(System.nanoTime() - backendStarted) / 1_000_000}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("videasy: backend-failed backend=${profile.backend} type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - backendStarted) / 1_000_000}")
                mappleLogError("videasy: backend-stack backend=${profile.backend}", e)
            }
        }

        val distinct = results.distinctBy { it.videoUrl }
        mappleLog("videasy: complete totalVideos=${distinct.size} profiles=${profiles.size}")
        return distinct
    }

    /**
     * Resolve VidFast's encrypted player handshake without loading its ad-heavy WebView.
     * All endpoints returned by the handshake are pinned to vidfast.vc before use.
     */
    private suspend fun getVidFastVideos(
        hoster: Hoster,
        episodeData: EpisodeData,
    ): List<Video> {
        val base = VIDFAST_BASE_URL.toHttpUrl()
        val pageUrl = base.newBuilder().apply {
            addPathSegment(if (episodeData.type == "movie") "movie" else "tv")
            addPathSegment(episodeData.tmdbId)
            if (episodeData.type == "tv") {
                addPathSegment(episodeData.season ?: "1")
                addPathSegment(episodeData.episode ?: "1")
            }
        }.build()
        val pageHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", "$VIDFAST_BASE_URL/")
            .set("Origin", VIDFAST_BASE_URL)
            .set("Accept", "*/*")
            .build()
        val html = protectedApiClient.newCall(
            Request.Builder().url(pageUrl).headers(pageHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidFast player page returned HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }

        val token = Regex("""\\\"(?:en|token)\\\":\\\"([^"\\]+)\\\"""")
            .find(html)?.groupValues?.get(1)
            ?: Regex("""["'](?:en|token)["']\s*:\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.get(1)
            ?: throw IOException("VidFast page did not expose its player token")

        val initHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Accept", "application/json")
            .build()

        // The current EncDec VidFast contract is a two-stage handshake. The
        // CSRF token returned by stage 1 must accompany both the stage-1 POST
        // and the stage-2 GET.
        suspend fun stagedHandshake(): VidFastInitDto? {
            val stage1Url = VIDFAST_DECRYPTION_BASE.toHttpUrl().newBuilder()
                .addPathSegment("enc-vidfast")
                .addQueryParameter("text", token)
                .addQueryParameter("stage", "1")
                .build()
            val stage1 = protectedApiClient.newCall(
                Request.Builder().url(stage1Url).headers(initHeaders).get().build(),
            ).await().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("VidFast stage-1 handshake returned HTTP ${response.code}")
                }
                customJson.decodeFromString<VidFastInitResponseDto>(response.body?.string().orEmpty())
            }
            if (stage1.status != 200) throw IOException("VidFast stage-1 handshake failed")
            val stage1Data = stage1.result ?: throw IOException("VidFast stage 1 returned no data")
            val stage1Endpoint = stage1Data.stage1?.let(::validatedVidFastEndpoint)
                ?: throw IOException("VidFast returned an invalid stage-1 endpoint")
            val stage1Csrf = stage1Data.token?.takeIf { token ->
                token.isNotBlank() && token.all { it.code in 0x21..0x7E }
            }
                ?: throw IOException("VidFast stage 1 returned no valid CSRF token")

            val stage1Headers = headers.newBuilder()
                .set("User-Agent", DEFAULT_USER_AGENT)
                .set("Referer", "$VIDFAST_BASE_URL/")
                .set("Origin", VIDFAST_BASE_URL)
                .set("X-Requested-With", "XMLHttpRequest")
                .set("X-CSRF-Token", stage1Csrf)
                .set("Accept", "*/*")
                .build()
            val stage1Text = protectedApiClient.newCall(
                Request.Builder()
                    .url(stage1Endpoint)
                    .headers(stage1Headers)
                    .post(ByteArray(0).toRequestBody())
                    .build(),
            ).await().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("VidFast stage-1 POST returned HTTP ${response.code}")
                }
                response.body?.string().orEmpty().takeIf(String::isNotBlank)
                    ?: throw IOException("VidFast stage-1 POST returned an empty token")
            }

            val stage2Url = VIDFAST_DECRYPTION_BASE.toHttpUrl().newBuilder()
                .addPathSegment("enc-vidfast")
                .addQueryParameter("text", stage1Text)
                .addQueryParameter("stage", "2")
                .build()
            val stage2 = protectedApiClient.newCall(
                Request.Builder().url(stage2Url).headers(stage1Headers).get().build(),
            ).await().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("VidFast stage-2 handshake returned HTTP ${response.code}")
                }
                customJson.decodeFromString<VidFastInitResponseDto>(response.body?.string().orEmpty())
            }
            if (stage2.status != 200) throw IOException("VidFast stage-2 handshake failed")
            return stage2.result
        }

        val handshake = stagedHandshake()?.takeIf {
            !it.servers.isNullOrBlank() && !it.stream.isNullOrBlank()
        } ?: throw IOException("VidFast staged handshake returned no endpoints")
        val serversUrl = handshake.servers?.let(::validatedVidFastEndpoint)
            ?: throw IOException("VidFast returned an invalid servers endpoint")
        val streamBase = handshake.stream?.let(::validatedVidFastEndpoint)
            ?: throw IOException("VidFast returned an invalid stream endpoint")
        val csrfToken = handshake.token?.takeIf { token ->
            token.isNotBlank() && token.all { it.code in 0x21..0x7E }
        }
            ?: throw IOException("VidFast returned no valid CSRF token")

        val playerHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", "$VIDFAST_BASE_URL/")
            .set("Origin", VIDFAST_BASE_URL)
            .set("X-Requested-With", "XMLHttpRequest")
            .set("X-CSRF-Token", csrfToken)
            .set("Accept", "*/*")
            .build()

        suspend fun decrypt(encrypted: String): String {
            if (encrypted.isBlank()) throw IOException("VidFast returned an empty encrypted payload")
            val body = VidFastDecryptRequestDto(encrypted).toJsonRequestBody(customJson)
            return protectedApiClient.post(
                "$VIDFAST_DECRYPTION_BASE/dec-vidfast",
                initHeaders,
                body,
            ).use { response ->
                if (!response.isSuccessful) {
                    throw IOException("VidFast payload decryption returned HTTP ${response.code}")
                }
                response.body?.string().orEmpty()
            }
        }

        val encryptedServers = protectedApiClient.newCall(
            Request.Builder()
                .url(serversUrl)
                .headers(playerHeaders)
                .post(ByteArray(0).toRequestBody())
                .build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidFast servers request returned HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        val serverResponse = customJson.decodeFromString<VidFastServersResponseDto>(decrypt(encryptedServers))
        if (serverResponse.status != 200) throw IOException("VidFast server-list decryption failed")
        val servers = serverResponse.result.orEmpty().filter { it.data.isNotBlank() }.take(8)
        if (servers.isEmpty()) throw IOException("VidFast returned no playable servers")

        val videos = mutableListOf<Video>()
        for (server in servers) {
            currentCoroutineContext().ensureActive()
            try {
                val streamUrl = streamBase.newBuilder()
                    .addPathSegment(server.data)
                    .build()
                val encryptedStream = protectedApiClient.newCall(
                    Request.Builder()
                        .url(streamUrl)
                        .headers(playerHeaders)
                        .post(ByteArray(0).toRequestBody())
                        .build(),
                ).await().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("VidFast stream request returned HTTP ${response.code}")
                    }
                    response.body?.string().orEmpty()
                }
                val decoded = customJson.decodeFromString<VidFastStreamResponseDto>(decrypt(encryptedStream))
                if (decoded.status != 200) throw IOException("VidFast stream decryption failed")
                val stream = decoded.result ?: throw IOException("VidFast stream response was empty")
                val url = stream.url?.takeIf(String::isNotBlank)
                    ?: throw IOException("VidFast server returned no stream URL")
                if (!isSafePublicHttpUrl(url)) {
                    throw IOException("VidFast returned a non-public or invalid stream URL")
                }
                val streamHeaders = headers.newBuilder()
                    .set("User-Agent", DEFAULT_USER_AGENT)
                    .set("Accept", "*/*")
                    .apply {
                        if (stream.noReferrer != true) {
                            set("Referer", "$VIDFAST_BASE_URL/")
                            set("Origin", VIDFAST_BASE_URL)
                        }
                    }
                    .build()
                val streamReferer = if (stream.noReferrer == true) "" else "$VIDFAST_BASE_URL/"
                val subtitles = stream.tracks.orEmpty().mapNotNull { track ->
                    val subtitleUrl = track.file?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    if (!isSafePublicHttpUrl(subtitleUrl)) return@mapNotNull null
                    Track(subtitleUrl, track.label?.takeIf(String::isNotBlank) ?: "Unknown")
                }.distinctBy { it.url }

                val label = server.name.ifBlank { server.description.ifBlank { "Server" } }
                val path = url.substringBefore('?').lowercase()
                when {
                    path.endsWith(".mp4") || path.endsWith(".m4v") -> {
                        if (probeDirectMedia(url, streamHeaders, hoster.hosterName)) {
                            videos += Video(
                                videoUrl = url,
                                videoTitle = "${hoster.hosterName} - $label",
                                headers = streamHeaders,
                                subtitleTracks = subtitles,
                            )
                        }
                    }
                    else -> when (readManifestType(url, streamHeaders, hoster.hosterName)) {
                        ManifestType.HLS -> {
                            val variants = playlistUtils.extractFromHls(
                                playlistUrl = url,
                                referer = streamReferer,
                                videoNameGen = { quality -> "${hoster.hosterName} - $label - $quality" },
                                subtitleList = subtitles,
                                masterHeaders = streamHeaders,
                                videoHeaders = streamHeaders,
                            )
                            videos += variants
                            if (variants.none { it.videoUrl == url }) {
                                videos.add(
                                    Video(
                                        videoUrl = url,
                                        videoTitle = "${hoster.hosterName} - $label - Auto (adaptive)",
                                        headers = streamHeaders,
                                        subtitleTracks = subtitles,
                                    ),
                                )
                            }
                        }
                        ManifestType.DASH -> {
                            val variants = playlistUtils.extractFromDash(
                                mpdUrl = url,
                                videoNameGen = { quality -> "${hoster.hosterName} - $label - $quality" },
                                mpdHeaders = streamHeaders,
                                videoHeaders = streamHeaders,
                                referer = streamReferer,
                                subtitleList = subtitles,
                            )
                            videos += variants
                            if (variants.none { it.videoUrl == url }) {
                                videos.add(
                                    Video(
                                        videoUrl = url,
                                        videoTitle = "${hoster.hosterName} - $label - Auto (adaptive)",
                                        headers = streamHeaders,
                                        subtitleTracks = subtitles,
                                    ),
                                )
                            }
                        }
                        null -> mappleLog("vidfast: server-skipped name=$label reason=unrecognized-manifest")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("vidfast: server-failed name=${server.name.ifBlank { "unknown" }} type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            }
        }
        val distinct = videos.distinctBy { it.videoUrl }
        mappleLog("vidfast: direct-api-finish servers=${servers.size} videos=${distinct.size}")
        return distinct
    }

    private fun validatedVidFastEndpoint(value: String): HttpUrl? {
        val url = runCatching { value.toHttpUrl() }.getOrNull() ?: return null
        return url.takeIf { it.scheme == "https" && it.host == "vidfast.vc" }
    }

    /**
     * Resolve VidLink's current API using its token-generation endpoint. The API
     * exposes either a master playlist or a set of quality-specific media URLs.
     */
    private suspend fun getVidLinkVideos(
        hoster: Hoster,
        episodeData: EpisodeData,
    ): List<Video> {
        val mediaType = if (episodeData.type == "tv") "tv" else "movie"
        val encodedIdUrl = VIDLINK_ENCRYPTION_URL.toHttpUrl().newBuilder()
            .addQueryParameter("text", episodeData.tmdbId)
            .build()
        val apiHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Accept", "application/json")
            .build()
        val encodedId = protectedApiClient.newCall(
            Request.Builder().url(encodedIdUrl).headers(apiHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidLink token endpoint returned HTTP ${response.code}")
            }
            customJson.decodeFromString<VidLinkEncodeDto>(response.body?.string().orEmpty())
                .result?.takeIf(String::isNotBlank)
                ?: throw IOException("VidLink token endpoint returned no encoded ID")
        }

        val apiUrl = VIDLINK_BASE_URL.toHttpUrl().newBuilder().apply {
            addPathSegment("api")
            addPathSegment("b")
            addPathSegment(mediaType)
            addPathSegment(encodedId)
            if (mediaType == "tv") {
                addPathSegment(episodeData.season ?: "1")
                addPathSegment(episodeData.episode ?: "1")
            }
            addQueryParameter("multiLang", "0")
        }.build()
        val playerHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", "$VIDLINK_BASE_URL/")
            .set("Origin", VIDLINK_BASE_URL)
            .set("X-Playback-Environment", "webkit")
            .set("Accept", "application/json")
            .build()
        val payload = protectedApiClient.newCall(
            Request.Builder().url(apiUrl).headers(playerHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidLink stream API returned HTTP ${response.code}")
            }
            customJson.decodeFromString<VidLinkResponseDto>(response.body?.string().orEmpty())
        }
        val stream = payload.stream ?: throw IOException("VidLink returned no stream data")
        val baseStreamHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", "$VIDLINK_BASE_URL/")
            .set("Origin", VIDLINK_BASE_URL)
            .set("Accept", "*/*")
            .build()

        // Only forward provider-supplied playback headers that are relevant to media
        // delivery. In particular, the signed CloudFront cookie is needed for VidLink's
        // WebKit/DASH lane; do not let arbitrary response fields become request headers.
        fun withProviderHeaders(base: Headers, values: Map<String, String>): Headers = base.newBuilder().apply {
            values.forEach { (name, value) ->
                if (name.lowercase() in setOf("referer", "origin", "user-agent", "accept", "cookie") &&
                    value.isNotBlank() && '\r' !in value && '\n' !in value
                ) {
                    set(name, value)
                }
            }
        }.build().let { providerHeaders ->
            if (providerHeaders["Cookie"] == null) {
                providerHeaders
            } else {
                providerHeaders.newBuilder().set(VIDLINK_COOKIE_SCOPE_HEADER, "1").build()
            }
        }

        val subtitles = stream.captions.orEmpty().mapNotNull { caption ->
            val url = caption.url?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            if (!isSafePublicHttpUrl(url)) return@mapNotNull null
            Track(url, caption.language?.takeIf(String::isNotBlank) ?: "Subtitles")
        }.distinctBy { it.url }
        val videos = mutableListOf<Video>()

        // Current VidLink web playback selects a DASH lane with signed playlist headers.
        // A cookie-bearing manifest is restricted to the known VidLink media CDN so it
        // cannot be forwarded to an unrelated public host.
        val playlist = stream.playlist?.takeIf(String::isNotBlank)
        if (playlist != null && stream.requiresProxy != true && isSafePublicHttpUrl(playlist)) {
            val playlistUrl = playlist.toHttpUrl()
            val playlistHeaders = withProviderHeaders(baseStreamHeaders, stream.playlistHeaders.orEmpty())
            val hasCookie = playlistHeaders["Cookie"] != null
            if (!hasCookie || isVidLinkCookieOrigin(playlistUrl)) {
                when (readManifestType(playlist, playlistHeaders, hoster.hosterName)) {
                    ManifestType.HLS -> {
                        val variants = playlistUtils.extractFromHls(
                            playlistUrl = playlist,
                            referer = "$VIDLINK_BASE_URL/",
                            videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                            subtitleList = subtitles,
                            masterHeaders = playlistHeaders,
                            videoHeaders = playlistHeaders,
                        )
                        if (variants.isNotEmpty()) videos += variants
                        if (variants.none { it.videoUrl == playlist }) {
                            videos.add(
                                0,
                                Video(
                                    videoUrl = playlist,
                                    videoTitle = "${hoster.hosterName} - Auto (adaptive)",
                                    headers = playlistHeaders,
                                    subtitleTracks = subtitles,
                                ),
                            )
                        }
                    }
                    ManifestType.DASH -> {
                        val variants = playlistUtils.extractFromDash(
                            mpdUrl = playlist,
                            videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                            mpdHeaders = playlistHeaders,
                            videoHeaders = playlistHeaders,
                            referer = "$VIDLINK_BASE_URL/",
                            subtitleList = subtitles,
                        )
                        if (variants.isNotEmpty()) videos += variants
                        if (variants.none { it.videoUrl == playlist }) {
                            videos.add(
                                0,
                                Video(
                                    videoUrl = playlist,
                                    videoTitle = "${hoster.hosterName} - Auto (adaptive)",
                                    headers = playlistHeaders,
                                    subtitleTracks = subtitles,
                                ),
                            )
                        }
                    }
                    null -> mappleLog("vidlink: playlist-rejected reason=unrecognized-manifest")
                }
            } else {
                mappleLog("vidlink: playlist-rejected reason=unexpected-cookie-host host=${playlistUrl.host}")
            }
        } else if (playlist != null) {
            mappleLog("vidlink: playlist-rejected reason=${if (stream.requiresProxy == true) "upstream-proxy-required" else "unsafe-url"}")
        }

        // Retain direct quality URLs only when VidLink explicitly marks them as
        // directly deliverable. Some current file-lane URLs require a relay and
        // return 429 when opened directly, so those must not be offered as playable.
        for ((quality, entry) in stream.qualities.orEmpty().entries.sortedByDescending {
            Regex("\\d+").find(it.key)?.value?.toIntOrNull() ?: 0
        }) {
            currentCoroutineContext().ensureActive()
            val url = entry.url?.takeIf(String::isNotBlank) ?: continue
            if (entry.requiresProxy == true || stream.requiresProxy == true) {
                mappleLog("vidlink: quality-skipped quality=$quality reason=upstream-proxy-required")
                continue
            }
            if (mediaType == "tv" &&
                (
                    (entry.se != null && entry.se != episodeData.season?.toIntOrNull()) ||
                        (entry.ep != null && entry.ep != episodeData.episode?.toIntOrNull())
                    )
            ) {
                mappleLog("vidlink: quality-skipped quality=$quality reason=episode-identity-mismatch")
                continue
            }
            if (!isSafePublicHttpUrl(url)) continue
            val qualityHeaders = withProviderHeaders(baseStreamHeaders, entry.headers.orEmpty())
            val qualityUrl = url.toHttpUrl()
            if (qualityHeaders["Cookie"] != null && !isVidLinkCookieOrigin(qualityUrl)) {
                mappleLog("vidlink: quality-skipped quality=$quality reason=unexpected-cookie-origin host=${qualityUrl.host}")
                continue
            }
            val path = url.substringBefore('?').lowercase()
            if (path.endsWith(".mp4") || path.endsWith(".m4v")) {
                if (!probeDirectMedia(url, qualityHeaders, hoster.hosterName)) continue
                val label = Regex("\\d+").find(quality)?.value?.let { "${it}p" } ?: quality
                videos += Video(
                    videoUrl = url,
                    videoTitle = "${hoster.hosterName} - $label",
                    headers = qualityHeaders,
                    subtitleTracks = subtitles,
                )
            } else {
                when (readManifestType(url, qualityHeaders, hoster.hosterName)) {
                    ManifestType.HLS -> videos += playlistUtils.extractFromHls(
                        playlistUrl = url,
                        referer = "$VIDLINK_BASE_URL/",
                        videoNameGen = { label -> "${hoster.hosterName} - $label" },
                        subtitleList = subtitles,
                        masterHeaders = qualityHeaders,
                        videoHeaders = qualityHeaders,
                    )
                    ManifestType.DASH -> videos += playlistUtils.extractFromDash(
                        mpdUrl = url,
                        videoNameGen = { label -> "${hoster.hosterName} - $label" },
                        mpdHeaders = qualityHeaders,
                        videoHeaders = qualityHeaders,
                        referer = "$VIDLINK_BASE_URL/",
                        subtitleList = subtitles,
                    )
                    null -> mappleLog("vidlink: quality-skipped quality=$quality reason=unrecognized-media")
                }
            }
        }

        // Cookie-bearing requests are scoped by mediaClient at every network exchange,
        // including redirects. The external player cannot enforce that same origin policy,
        // so never hand a signed cookie to it; retain only cookie-free playable outputs.
        val cookieBearingVideos = videos.count { it.headers?.get("Cookie") != null }
        if (cookieBearingVideos > 0) {
            mappleLog("vidlink: playback-handoff-skipped cookieBearing=$cookieBearingVideos reason=external-player-cannot-enforce-cookie-origin")
        }
        return videos.filter { video ->
            video.headers?.get("Cookie") == null && isSafePublicHttpUrl(video.videoUrl)
        }.distinctBy { it.videoUrl }
    }

    /**
     * Resolve VixSrc through its public API and embed page, then pass the tokenized
     * master playlist directly to the native HLS extractor.
     */
    private suspend fun getVixSrcVideos(
        hoster: Hoster,
        embedUrl: String,
        episodeData: EpisodeData,
    ): List<Video> {
        val originUrl = embedUrl.toHttpUrl()
        val origin = "${originUrl.scheme}://${originUrl.host}"
        val apiUrl = origin.toHttpUrl().newBuilder().apply {
            addPathSegment("api")
            addPathSegment(episodeData.type)
            addPathSegment(episodeData.tmdbId)
            if (episodeData.type == "tv") {
                addPathSegment(episodeData.season ?: "1")
                addPathSegment(episodeData.episode ?: "1")
            }
        }.build()
        val apiHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", embedUrl)
            .set("Origin", origin)
            .set("Accept", "application/json, text/plain, */*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()

        val src = mediaClient.newCall(
            Request.Builder().url(apiUrl).headers(apiHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VixSrc API returned HTTP ${response.code}")
            }
            customJson.decodeFromString<VixSrcApiDto>(response.body?.string().orEmpty())
                .src.takeIf(String::isNotBlank)
                ?: throw IOException("VixSrc API returned no embed page")
        }
        val embedPageUrl = originUrl.resolve(src)
            ?: throw IOException("VixSrc returned an invalid embed page URL")
        if (!isSafePublicHttpUrl(embedPageUrl.toString()) ||
            embedPageUrl.host != originUrl.host
        ) {
            throw IOException("VixSrc returned an unsafe or off-origin embed page")
        }

        val pageHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", embedUrl)
            .set("Origin", origin)
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()
        val html = mediaClient.newCall(
            Request.Builder().url(embedPageUrl).headers(pageHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VixSrc embed page returned HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }

        val playlistObject = Regex(
            """(?:window\.)?masterPlaylist\s*=\s*(\{[\s\S]*?\})""",
        ).find(html)?.groupValues?.get(1)
        fun property(name: String): String? {
            val pattern = Regex("""["']?$name["']?\s*:\s*["']([^"']+)["']""")
            return listOfNotNull(playlistObject, html).firstNotNullOfOrNull { scope ->
                pattern.find(scope)?.groupValues?.get(1)?.replace("\\/", "/")
            }
        }

        val rawPlaylist = property("url")
        val token = property("token")
            ?: throw IOException("VixSrc embed page did not expose its playlist token")
        val expires = Regex("""["']?expires["']?\s*:\s*["']?(\d{9,13})""")
            .find(listOfNotNull(playlistObject, html).joinToString("\n"))?.groupValues?.get(1)
            ?: throw IOException("VixSrc embed page did not expose token expiry")
        val expiresValue = expires.toLongOrNull()
            ?: throw IOException("VixSrc returned an invalid token expiry")
        val expiresAtMs = if (expires.length > 10) expiresValue else expiresValue * 1000L
        if (expiresAtMs <= System.currentTimeMillis() + 60_000L) {
            throw IOException("VixSrc playlist token is expired or too close to expiry")
        }

        val playlistBase = rawPlaylist?.let { originUrl.resolve(it) }?.takeIf { candidate ->
            candidate.scheme == "https" &&
                candidate.host in VIXSRC_PLAYLIST_HOSTS &&
                isSafePublicHttpUrl(candidate.toString())
        }
        // VixSrc only permits the FHD rendition set when the embed session
        // explicitly advertises it. Sending h=1 unconditionally can make the
        // playlist endpoint reject otherwise playable sessions.
        val canPlayFhd = VIXSRC_CAN_PLAY_FHD_REGEX.find(html)
            ?.groupValues?.get(1)
            ?.equals("true", ignoreCase = true) == true

        fun buildPlaylistUrl(baseUrl: HttpUrl): String {
            val builder = baseUrl.newBuilder()
                .removeAllQueryParameters("h")
                .setQueryParameter("token", token)
                .setQueryParameter("expires", expires)
                .setQueryParameter("lang", "en")
            if (canPlayFhd) builder.setQueryParameter("h", "1")
            return builder.build().toString()
        }

        // The embed can advertise several mirror playlists. Try its active
        // mirror first, then the remaining mirrors, and finally masterPlaylist.
        val mirrorPlaylists = VIXSRC_SERVERS_REGEX.findAll(html).mapNotNull { match ->
            val rawUrl = match.groupValues[3]
                .replace("\\/", "/")
                .replace("\\u0026", "&")
            val mirrorBase = originUrl.resolve(rawUrl) ?: return@mapNotNull null
            if (mirrorBase.scheme != "https" ||
                mirrorBase.host !in VIXSRC_PLAYLIST_HOSTS ||
                !isSafePublicHttpUrl(mirrorBase.toString())
            ) {
                return@mapNotNull null
            }
            val active = match.groupValues[2].trim().let { it == "true" || it == "1" }
            Triple(match.groupValues[1], active, buildPlaylistUrl(mirrorBase))
        }.sortedByDescending { it.second }.toList()
        val playlistUrls = (
            mirrorPlaylists.map { it.third } + listOfNotNull(playlistBase?.let(::buildPlaylistUrl))
            ).distinct()
        if (playlistUrls.isEmpty()) {
            throw IOException("VixSrc embed page did not expose any trusted playlist URLs")
        }

        // VixSrc's AES-128 key endpoint (/storage/enc.key) is served from
        // the site origin and rejects some third-party player requests when
        // they carry the nested embed URL as Referer. Use the first-party site
        // root for media/key requests; keep the full embed URL on page/API fetches.
        val mediaReferer = "$origin/"
        val streamHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", mediaReferer)
            .set("Origin", origin)
            .set("Accept", "*/*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()

        val referer = mediaReferer
        for ((index, playlistUrl) in playlistUrls.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!isSafePublicHttpUrl(playlistUrl)) continue
            try {
                val variants = when (readManifestType(playlistUrl, streamHeaders, hoster.hosterName)) {
                    ManifestType.HLS -> playlistUtils.extractFromHls(
                        playlistUrl = playlistUrl,
                        referer = referer,
                        videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                        subtitleList = emptyList(),
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                    )
                    ManifestType.DASH -> playlistUtils.extractFromDash(
                        mpdUrl = playlistUrl,
                        videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                        mpdHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        referer = referer,
                    )
                    null -> emptyList()
                }.filter { isSafePublicHttpUrl(it.videoUrl) }

                // readManifestType already validated this MPD/HLS response. Keep the
                // master URL even when the helper cannot expand SegmentTemplate-based DASH
                // representations into standalone rendition URLs.
                if (variants.isNotEmpty()) {
                    mappleLog("vixsrc: playlist-selected candidate=${index + 1} mirrors=${playlistUrls.size} canPlayFhd=$canPlayFhd variants=${variants.size}")
                } else {
                    mappleLog("vixsrc: playlist-master-retained candidate=${index + 1} reason=no-standalone-variants canPlayFhd=$canPlayFhd")
                }
                val adaptive = Video(
                    videoUrl = playlistUrl,
                    videoTitle = "${hoster.hosterName} - Auto (adaptive)",
                    headers = streamHeaders,
                )
                return if (variants.any { it.videoUrl == playlistUrl }) variants else listOf(adaptive) + variants
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("vixsrc: playlist-failed candidate=${index + 1} type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            }
        }
        throw IOException("VixSrc did not return a usable HLS or DASH playlist from ${playlistUrls.size} candidate(s)")
    }

    /**
     * Resolve VidSrc CC through its V2 API instead of the unrelated legacy /mediainfo API.
     * The embed page supplies the per-title data ID and metadata value used by its servers API.
     */
    private suspend fun getVidSrcCcVideos(
        hoster: Hoster,
        embedUrl: String,
        episodeData: EpisodeData,
    ): List<Video> {
        val mediaId = episodeData.tmdbId
        val season = episodeData.season ?: "1"
        val episode = episodeData.episode ?: "1"
        val mediaType = episodeData.type
        val requestedEmbedUrl = embedUrl.toHttpUrl()
        val siteOrigin = "${requestedEmbedUrl.scheme}://${requestedEmbedUrl.host}"
        val pageHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", "$siteOrigin/")
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()

        // The native VidSrc CC API flow is documented against /v2/embed/.
        // Prefer that known page shape, then retry the configured /v3/embed/ URL
        // if the legacy page is unavailable or no longer exposes its metadata.
        val embedCandidates = buildList {
            if (requestedEmbedUrl.encodedPath.startsWith("/v3/embed/")) {
                add(
                    requestedEmbedUrl.newBuilder()
                        .encodedPath(requestedEmbedUrl.encodedPath.replaceFirst("/v3/embed/", "/v2/embed/"))
                        .build(),
                )
            }
            add(requestedEmbedUrl)
        }.distinct()
        var dataId: String? = null
        var metadataValue: String? = null
        var lastEmbedError: Exception? = null
        for ((index, candidateUrl) in embedCandidates.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val pageHtml = mediaClient.newCall(
                    Request.Builder().url(candidateUrl).headers(pageHeaders).get().build(),
                ).await().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("VidSrc embed page returned HTTP ${response.code}")
                    }
                    response.body?.string().orEmpty()
                }
                if (pageHtml.isBlank()) throw IOException("VidSrc embed page returned an empty response")
                val candidateDataId = Regex("""data-id=["']([^"']+)["']\s+data-number=""")
                    .find(pageHtml)?.groupValues?.get(1)
                val candidateMetadata = Regex("""\bvar\s+v\s*=\s*["']([^"']+)["']""")
                    .find(pageHtml)?.groupValues?.get(1)
                if (candidateDataId.isNullOrBlank() || candidateMetadata.isNullOrBlank()) {
                    throw IOException("VidSrc embed page did not contain required server metadata")
                }
                dataId = candidateDataId
                metadataValue = candidateMetadata
                mappleLog("vidsrc: embed-page-success candidate=${index + 1} path=${candidateUrl.encodedPath}")
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastEmbedError = e
                mappleLog("vidsrc: embed-page-failed candidate=${index + 1} path=${candidateUrl.encodedPath} type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            }
        }
        val resolvedDataId = dataId
            ?: throw lastEmbedError ?: IOException("VidSrc embed page returned no usable server metadata")
        val resolvedMetadataValue = metadataValue
            ?: throw lastEmbedError ?: IOException("VidSrc embed page returned no usable metadata value")

        val encryptedId = rc4(
            "78B22E5E862BC".toByteArray(Charsets.UTF_8),
            mediaId.toByteArray(Charsets.UTF_8),
        )
        val nestedBase64 = Base64.encodeToString(
            Base64.encodeToString(encryptedId, Base64.NO_WRAP).toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )
        // The provider URL-encodes the value once itself and once when assembling the query.
        val encodedVrf = pctEncode(nestedBase64)

        val serversUrl = "https://vidsrc.cc/api/episodes/$resolvedDataId/servers".toHttpUrl()
            .newBuilder()
            .addQueryParameter("id", mediaId)
            .addQueryParameter("season", season)
            .addQueryParameter("episode", episode)
            .addQueryParameter("type", mediaType)
            .addQueryParameter("isMobile", "false")
            .addQueryParameter("v", resolvedMetadataValue)
            .addQueryParameter("vrf", encodedVrf)
            .build()

        val apiHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Origin", siteOrigin)
            .set("Referer", "$siteOrigin/")
            .set("Accept", "application/json, text/plain, */*")
            .build()

        val serverList = mediaClient.newCall(
            Request.Builder().url(serversUrl).headers(apiHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidSrc server list returned HTTP ${response.code}")
            }
            customJson.decodeFromString<VidSrcServerListDto>(response.body?.string().orEmpty())
        }
        val serverHash = serverList.data.firstOrNull {
            it.name.equals("VidCloud", ignoreCase = true) && it.hash.isNotBlank()
        }?.hash ?: serverList.data.firstOrNull { it.hash.isNotBlank() }?.hash
            ?: throw IOException("VidSrc returned no usable server hashes")

        val sourceUrl = "https://vidsrc.cc/api/source/$serverHash"
        val sourceResponse = mediaClient.newCall(
            Request.Builder().url(sourceUrl).headers(apiHeaders).get().build(),
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("VidSrc source API returned HTTP ${response.code}")
            }
            customJson.decodeFromString<VidSrcSourceResponseDto>(response.body?.string().orEmpty())
        }
        val sourceData = sourceResponse.data
            ?: throw IOException("VidSrc source API returned no data")
        val source = sourceData.source?.takeIf(String::isNotBlank)
            ?: throw IOException("VidSrc source API returned no stream URL")
        if (!isSafePublicHttpUrl(source)) {
            throw IOException("VidSrc returned a non-public or invalid stream URL")
        }

        val streamHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Origin", siteOrigin)
            .set("Referer", "$siteOrigin/")
            .set("Accept", "*/*")
            .build()
        val subtitles = sourceData.subtitles.mapNotNull {
            val url = it.file.takeIf(String::isNotBlank) ?: return@mapNotNull null
            if (!isSafePublicHttpUrl(url)) return@mapNotNull null
            Track(url, it.label?.takeIf(String::isNotBlank) ?: "Unknown")
        }

        val sourcePath = source.substringBefore('?').lowercase()
        if (sourcePath.endsWith(".mp4") || sourcePath.endsWith(".m4v")) {
            if (!probeDirectMedia(source, streamHeaders, hoster.hosterName)) return emptyList()
            return listOf(
                Video(
                    videoUrl = source,
                    videoTitle = "${hoster.hosterName} - Direct",
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        return when (readManifestType(source, streamHeaders, hoster.hosterName)) {
            ManifestType.HLS -> extractVideos(hoster, source, streamHeaders, subtitles)
            ManifestType.DASH -> {
                val variants = playlistUtils.extractFromDash(
                    mpdUrl = source,
                    videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                    mpdHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    referer = "$siteOrigin/",
                    subtitleList = subtitles,
                )
                val adaptive = Video(
                    videoUrl = source,
                    videoTitle = "${hoster.hosterName} - Auto (adaptive)",
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                )
                if (variants.any { it.videoUrl == source }) variants else listOf(adaptive) + variants
            }
            null -> emptyList()
        }
    }

    private fun pctEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val encoded = StringBuilder(bytes.size * 3)
        for (raw in bytes) {
            val char = raw.toInt() and 0xFF
            val unreserved = char in 0x30..0x39 || char in 0x41..0x5A ||
                char in 0x61..0x7A || char == 0x2D || char == 0x2E || char == 0x5F || char == 0x7E
            if (unreserved) {
                encoded.append(char.toChar())
            } else {
                encoded.append("%%%02X".format(char))
            }
        }
        return encoded.toString()
    }

    private fun doubleEncode(value: String): String = pctEncode(pctEncode(value))

    private suspend fun getEmbedVideos(hoster: Hoster): List<Video> {
        val embedData = customJson.decodeFromString<EmbedInternalData>(hoster.internalData.removePrefix(EMBED_PREFIX))
        val embedUrl = embedData.url

        // Mapple's current Server 2 is www.vidfast.pro. The older vidfast.vc
        // EncDec resolver targets a different player contract; sniff the current embed directly.

        // VidLink's current API returns either a playlist or per-quality direct URLs.
        // Resolve it natively to avoid relying on WebView interception for media requests.
        if (hoster.hosterName.startsWith("Server 3")) {
            try {
                mappleLog("vidlink: direct-api-start type=${embedData.episodeData.type} mediaId=${embedData.episodeData.tmdbId}")
                val directVideos = getVidLinkVideos(hoster, embedData.episodeData)
                if (directVideos.isNotEmpty()) {
                    mappleLog("vidlink: direct-api-success videos=${directVideos.size}")
                    return directVideos
                }
                mappleLog("vidlink: direct-api-empty; falling back to WebView")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("vidlink: direct-api-failed type=${e::class.simpleName} message=${diagnosticError(e.message)}; falling back to WebView")
                mappleLogError("vidlink: direct-api-stack", e)
            }
        }

        // Server 4 is Mapple's Videasy player. Prefer the native source API, with WebView fallback.
        if (hoster.hosterName.startsWith("Server 4")) {
            try {
                mappleLog("videasy: direct-api-start type=${embedData.episodeData.type} mediaId=${embedData.episodeData.tmdbId}")
                val directVideos = getVideasyVideos(hoster, embedUrl, embedData.episodeData)
                if (directVideos.isNotEmpty()) {
                    mappleLog("videasy: direct-api-success videos=${directVideos.size}")
                    return directVideos
                }
                mappleLog("videasy: direct-api-empty; falling back to WebView")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("videasy: direct-api-failed type=${e::class.simpleName} message=${diagnosticError(e.message)}; falling back to WebView")
                mappleLogError("videasy: direct-api-stack", e)
            }
        }

        // Resolve VixSrc directly before falling back to its WebView player. This avoids
        // relying on WebView request interception for HLS rendition, audio, and key requests.
        if (hoster.hosterName.startsWith("Server 6")) {
            try {
                mappleLog("vixsrc: direct-api-start type=${embedData.episodeData.type} mediaId=${embedData.episodeData.tmdbId}")
                val directVideos = getVixSrcVideos(hoster, embedUrl, embedData.episodeData)
                if (directVideos.isNotEmpty()) {
                    mappleLog("vixsrc: direct-api-success videos=${directVideos.size}")
                    return directVideos
                }
                mappleLog("vixsrc: direct-api-empty; falling back to WebView")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("vixsrc: direct-api-failed type=${e::class.simpleName} message=${diagnosticError(e.message)}; falling back to WebView")
                mappleLogError("vixsrc: direct-api-stack", e)
            }
        }

        // Server 5 now uses the current official VidSrc embed domain. Let the
        // shared WebView sniffer resolve its manifest instead of calling the retired
        // vidsrc.cc v2/v3 metadata endpoints.

        val origin = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        // Preserve the actual embed-page URL as Referer. Some HLS providers validate
        // key/segment requests against the player page path, not merely the site origin.
        val streamHeaders = headers.newBuilder()
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("Referer", embedUrl)
            .set("Origin", origin)
            .set("Accept", "*/*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()

        mappleLog("embed: sniff-start server=${hoster.hosterName} url=${diagnosticUrl(embedUrl)}")
        val sniffStarted = System.nanoTime()
        val sniffed = embedSniffer.sniff(embedUrl) { candidate ->
            val candidatePath = candidate.substringBefore('?').lowercase()
            if (candidatePath.endsWith(".mp4") || candidatePath.endsWith(".m4v")) {
                probeDirectMedia(candidate, streamHeaders, hoster.hosterName)
            } else {
                readManifestType(candidate, streamHeaders, hoster.hosterName) != null
            }
        }
        mappleLog("embed: sniff-finish server=${hoster.hosterName} candidates=${sniffed.streamUrls.size} subtitles=${sniffed.subtitleUrls.size} elapsedMs=${(System.nanoTime() - sniffStarted) / 1_000_000}")
        val subtitles = sniffed.subtitleUrls.mapIndexed { index, url -> Track(url, "Subtitle ${index + 1}") }
        val videoNameGen = { quality: String -> "${hoster.hosterName} - $quality" }

        for ((index, streamUrl) in sniffed.streamUrls.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!isSafePublicHttpUrl(streamUrl)) {
                mappleLog("embed: candidate-rejected server=${hoster.hosterName} index=${index + 1} reason=non-public-or-invalid-url url=${diagnosticUrl(streamUrl)}")
                continue
            }
            val streamPath = streamUrl.substringBefore('?').lowercase()
            if (streamPath.endsWith(".mp4") || streamPath.endsWith(".m4v")) {
                val alreadyValidated = streamUrl == sniffed.validatedStreamUrl
                if (!alreadyValidated && !probeDirectMedia(streamUrl, streamHeaders, hoster.hosterName)) {
                    mappleLog("embed: direct-file-rejected server=${hoster.hosterName} candidate=${index + 1} reason=failed-media-probe url=${diagnosticUrl(streamUrl)}")
                    continue
                }
                mappleLog("embed: direct-file-selected server=${hoster.hosterName} candidate=${index + 1} reusedValidation=${streamUrl == sniffed.validatedStreamUrl} url=${diagnosticUrl(streamUrl)} subtitles=${subtitles.size}")
                return listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "${hoster.hosterName} - MP4",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
            mappleLog("embed: candidate-check server=${hoster.hosterName} index=${index + 1} url=${diagnosticUrl(streamUrl)}")
            val manifestType = readManifestType(streamUrl, streamHeaders, hoster.hosterName)
            if (manifestType == null) {
                mappleLog("embed: candidate-rejected server=${hoster.hosterName} index=${index + 1} reason=not-a-valid-manifest")
                continue
            }
            mappleLog("embed: candidate-type server=${hoster.hosterName} index=${index + 1} type=$manifestType")
            val extractStarted = System.nanoTime()
            val variants = try {
                when (manifestType) {
                    ManifestType.HLS -> playlistUtils.extractFromHls(
                        playlistUrl = streamUrl,
                        referer = "$origin/",
                        videoNameGen = videoNameGen,
                        subtitleList = subtitles,
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                    )
                    ManifestType.DASH -> playlistUtils.extractFromDash(
                        mpdUrl = streamUrl,
                        videoNameGen = videoNameGen,
                        mpdHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        referer = "$origin/",
                        subtitleList = subtitles,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog(
                    "embed: candidate-extraction-failed server=${hoster.hosterName} index=${index + 1} " +
                        "type=${e::class.simpleName} message=${diagnosticError(e.message)}",
                )
                mappleLogError("embed: candidate-extraction-stack server=${hoster.hosterName} index=${index + 1}", e)
                emptyList()
            }

            currentCoroutineContext().ensureActive()
            mappleLog("embed: candidate-extraction-finish server=${hoster.hosterName} index=${index + 1} variants=${variants.size} qualities=${variants.map { it.videoTitle }} elapsedMs=${(System.nanoTime() - extractStarted) / 1_000_000}")
            val adaptive = Video(
                videoUrl = streamUrl,
                videoTitle = "${hoster.hosterName} - Auto (adaptive)",
                headers = streamHeaders,
                subtitleTracks = subtitles,
            )
            val usableVariants = if (manifestType == ManifestType.DASH) {
                variants.filter { variant -> isSafePublicHttpUrl(variant.videoUrl) }
            } else {
                variants
            }
            if (usableVariants.size != variants.size) {
                mappleLog("embed: dash-variants-filtered server=${hoster.hosterName} rejected=${variants.size - usableVariants.size}")
            }
            val videos = if (usableVariants.any { it.videoUrl == streamUrl }) {
                usableVariants
            } else {
                listOf(adaptive) + usableVariants
            }
            mappleLog(
                "embed ${hoster.hosterName}: selected candidate ${index + 1} " +
                    "type=$manifestType videos=${videos.size} url=${diagnosticUrl(streamUrl)}",
            )
            return videos
        }

        mappleLog("embed: all-candidates-exhausted server=${hoster.hosterName} candidates=${sniffed.streamUrls.size} subtitles=${sniffed.subtitleUrls.size}")
        throw Exception(
            "No usable HLS or DASH manifest found for ${hoster.hosterName} " +
                "(${sniffed.streamUrls.size} candidates checked)",
        )
    }

    private suspend fun readManifestType(url: String, requestHeaders: Headers, hosterName: String): ManifestType? {
        val startedAt = System.nanoTime()
        return try {
            if (!withContext(Dispatchers.IO) { isSafePublicHttpUrl(url) }) {
                mappleLog("manifest: blocked non-public destination url=${diagnosticUrl(url)}")
                return null
            }
            val request = Request.Builder()
                .url(url)
                .headers(requestHeaders)
                .get()
                .build()
            mappleLog("manifest: request-start server=$hosterName url=${diagnosticUrl(url)}")
            mediaClient.newCall(request).await().use { response ->
                mappleLog("manifest: response server=$hosterName status=${response.code} contentType=${response.header("Content-Type")} contentLength=${response.body?.contentLength()} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
                if (!response.isSuccessful) {
                    mappleLog("embed manifest HTTP ${response.code} server=$hosterName url=${diagnosticUrl(url)}")
                    return null
                }

                // Read a bounded prefix, tolerating short reads until the signature is known.
                // The cap prevents a hostile endpoint from forcing an unbounded manifest buffer.
                val prefix = Buffer()
                val source = response.body?.source() ?: return null
                var manifestType: ManifestType? = null
                while (prefix.size < MPD_SNIFF_BYTES) {
                    val remaining = MPD_SNIFF_BYTES.toLong() - prefix.size
                    val read = source.read(prefix, minOf(4_096L, remaining))
                    if (read == -1L) break
                    val sample = prefix.clone().readUtf8()
                    val normalized = sample.removePrefix("\uFEFF").trimStart()
                    manifestType = when {
                        normalized.startsWith("#EXTM3U") -> ManifestType.HLS
                        MPD_ROOT_REGEX.containsMatchIn(normalized) -> ManifestType.DASH
                        else -> null
                    }
                    if (manifestType != null) break
                }
                if (manifestType == null) {
                    mappleLog("embed response is not a manifest server=$hosterName type=${response.header("Content-Type").orEmpty()} url=${diagnosticUrl(url)}")
                } else {
                    mappleLog("manifest: detected server=$hosterName type=$manifestType sniffBytes=${prefix.size}")
                }
                manifestType
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mappleLog("manifest: request-failed server=$hosterName type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            mappleLogError("manifest: request-stack server=$hosterName", e)
            null
        }
    }

    private suspend fun probeDirectMedia(url: String, requestHeaders: Headers, hosterName: String): Boolean {
        if (!isSafePublicHttpUrl(url)) return false
        return try {
            val request = Request.Builder()
                .url(url)
                .headers(requestHeaders.newBuilder().set("Range", "bytes=0-0").build())
                .get()
                .build()
            mediaClient.newCall(request).await().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                    .substringBefore(';').trim().lowercase()
                val valid = response.isSuccessful &&
                    (contentType.startsWith("video/") || contentType == "application/octet-stream")
                mappleLog("media: direct-probe server=$hosterName status=${response.code} contentType=$contentType valid=$valid url=${diagnosticUrl(url)}")
                valid
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mappleLog("media: direct-probe-failed server=$hosterName type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            false
        }
    }

    private enum class ManifestType {
        HLS,
        DASH,
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> = filter {
        it.hosterName in preferences.hostersPref
    }.sortedWith(
        compareBy<Hoster> { it.hosterName != preferences.serverPref }
            .thenBy { serverNumber(it.hosterName) },
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.qualityPref
        mappleLog("videos: sort-start count=$size qualityPreference=$quality")
        // Auto prefers an adaptive master. Fixed preferences choose an exact match,
        // then the closest lower rendition, and only then a higher-than-requested rendition.
        val target = quality.toIntOrNull()
        val sorted = if (quality == "auto" || target == null) {
            sortedWith(
                compareByDescending<Video> { it.videoTitle.contains("Auto (adaptive)", ignoreCase = true) }
                    .thenByDescending { videoResolution(it) ?: 0 },
            )
        } else {
            sortedWith(
                compareBy<Video> { video ->
                    val resolution = videoResolution(video)
                    when {
                        resolution == target -> 0
                        resolution != null && resolution < target -> 1
                        resolution != null -> 2
                        else -> 3
                    }
                }.thenBy { video ->
                    val resolution = videoResolution(video)
                    when {
                        resolution == null -> Int.MAX_VALUE
                        resolution < target -> -resolution
                        else -> resolution
                    }
                },
            )
        }
        mappleLog("videos: sort-result count=${sorted.size} order=${sorted.map { it.videoTitle }.take(20)}")
        // Do not force the device's aspect ratio onto the stream. The display orientation
        // says nothing about the video's encoded aspect ratio and can stretch/crop playback.
        return sorted.mapIndexed { index, video ->
            video.copy(preferred = index == 0)
        }
    }

    private fun videoResolution(video: Video): Int? = RESOLUTION_REGEX.find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull()

    private fun serverNumber(value: String): Int = SERVER_NUMBER_REGEX.find(value)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private suspend fun getSubtitles(data: EpisodeData): List<Track> {
        val url = if (data.type == "movie") {
            "$subtitleApi/search?id=${data.tmdbId}"
        } else {
            "$subtitleApi/search?id=${data.tmdbId}&season=${data.season}&episode=${data.episode}"
        }

        val subLimit = (preferences.subLimitPref.toIntOrNull() ?: PREF_SUB_LIMIT_DEFAULT.toInt())
            .coerceIn(0, 100)
        val preferredSubLang = preferences.subLangPref.trim()
        val subUrl = url.toHttpUrl().newBuilder().apply {
            addQueryParameter("key", wyzieApiKey)
            addQueryParameter("format", "srt,vtt")
            preferredSubLang.takeIf(String::isNotBlank)?.let {
                addQueryParameter("language", it)
            }
        }.build()

        val startedAt = System.nanoTime()
        mappleLog("subtitles: request-start mediaId=${data.tmdbId} type=${data.type} season=${data.season ?: "-"} episode=${data.episode ?: "-"} language=${preferredSubLang.ifBlank { "default" }} endpoint=${diagnosticUrl(subUrl.toString())}")
        return try {
            val subtitles = protectedApiClient.newCall(
                Request.Builder().url(subUrl).get().build(),
            ).await().use { response ->
                mappleLog("subtitles: http-response status=${response.code} contentType=${response.header("Content-Type")} contentLength=${response.body?.contentLength()}")
                if (response.code == 404) {
                    mappleLog("subtitles: no-results mediaId=${data.tmdbId} type=${data.type}; provider returned 404")
                    return emptyList()
                }
                if (!response.isSuccessful) {
                    throw IOException("Wyzie subtitle search returned HTTP ${response.code}")
                }
                response.parseAs<List<SubtitleDto>>()
            }.asSequence()
                .filter { it.url.isNotBlank() && isSafePublicHttpUrl(it.url) }
                .distinctBy { it.url }
                // Rank the preferred language before applying the limit, otherwise a long
                // provider list can truncate every preferred-language subtitle.
                .sortedByDescending {
                    preferredSubLang.isNotBlank() && it.language.startsWith(preferredSubLang, ignoreCase = true)
                }
                .take(subLimit)
                .map { sub ->
                    val langLabel = if (sub.isHearingImpaired) "${sub.language} (CC)" else sub.language
                    Track(sub.url, langLabel)
                }
                .toList()
            mappleLog("subtitles: response selected=${subtitles.size} configuredLimit=$subLimit preferredLanguage=$preferredSubLang elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            subtitles
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mappleLog("subtitles: failed type=${e::class.simpleName} message=${diagnosticError(e.message)} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            mappleLogError("subtitles: stack", e)
            emptyList()
        }
    }

    private class PlaybackSessionRejectedException(endpoint: String, status: Int) : IOException("$endpoint rejected the cached request token (HTTP $status)")

    private suspend fun getPlaybackToken(
        episodeData: EpisodeData,
        requestToken: String,
    ): Pair<String, String> = try {
        requestToken to getPlaybackTokenOnce(episodeData, requestToken)
    } catch (e: PlaybackSessionRejectedException) {
        mappleLog("playback-session: rejected-request-token; invalidating and retrying once")
        invalidateSessionToken(requestToken)
        val refreshedToken = getRequestToken()
        if (refreshedToken == requestToken) throw e
        try {
            refreshedToken to getPlaybackTokenOnce(episodeData, refreshedToken)
        } catch (retryError: PlaybackSessionRejectedException) {
            invalidateSessionToken(refreshedToken)
            throw retryError
        }
    }

    private suspend fun getPlaybackTokenOnce(
        episodeData: EpisodeData,
        requestToken: String,
    ): String {
        val initPayload = PlaybackInitRequest(
            mediaId = episodeData.tmdbId.toInt(),
            mediaType = episodeData.type,
            tvSlug = episodeData.tvSlug,
            requestToken = requestToken,
        )

        val apiHeaders = headers.newBuilder()
            .set("Content-Type", "application/json")
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .set("Accept-Language", "en-US,en;q=0.9")
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .build()

        // First call: get challenge
        diagStep = "POST /api/media-session (challenge)"
        val challengeStarted = System.nanoTime()
        mappleLog("playback-session: challenge-start mediaId=${episodeData.tmdbId} type=${episodeData.type} tvSlug=${episodeData.tvSlug.ifBlank { "-" }}")
        val challengeResponse = credentialClient.post(
            "$baseUrl/api/media-session",
            apiHeaders,
            initPayload.toJsonRequestBody(customJson),
            ensureSuccess = false,
        ).use { response ->
            mappleLog("playback-session: challenge-http status=${response.code} contentType=${response.header("Content-Type")}")
            response.parsePlaybackInit("challenge")
        }
        mappleLog("playback-session: challenge-result success=${challengeResponse.success} tokenPresent=${challengeResponse.token != null} requiresPow=${challengeResponse.requiresPow} powPresent=${challengeResponse.pow != null} elapsedMs=${(System.nanoTime() - challengeStarted) / 1_000_000}")

        if (challengeResponse.success && challengeResponse.token != null) {
            // No PoW required
            mappleLog("playback-session: token-issued path=direct")
            return challengeResponse.token
        }

        if (!challengeResponse.requiresPow || challengeResponse.pow == null) {
            throw Exception("Playback init failed: ${challengeResponse.success}")
        }

        // Solve PoW
        val pow = challengeResponse.pow
        mappleLog("playback-session: pow-required difficulty=${pow.difficulty} challengeIdPresent=${pow.challengeId.isNotBlank()} challengeLength=${pow.challenge.length}")
        val powStarted = System.nanoTime()
        val nonce = solvePow(pow.challenge, pow.difficulty)
        mappleLog("playback-session: pow-solved difficulty=${pow.difficulty} nonceLength=${nonce.length} elapsedMs=${(System.nanoTime() - powStarted) / 1_000_000}")

        // Second call: submit the solved proof of work.
        diagStep = "POST /api/media-session (PoW)"
        val powPayload = initPayload.copy(
            pow = PowSolution(
                challengeId = pow.challengeId,
                nonce = nonce,
            ),
        )

        val submitStarted = System.nanoTime()
        val tokenResponse = credentialClient.post(
            "$baseUrl/api/media-session",
            apiHeaders,
            powPayload.toJsonRequestBody(customJson),
            ensureSuccess = false,
        ).use { response ->
            mappleLog("playback-session: pow-http status=${response.code} contentType=${response.header("Content-Type")}")
            response.parsePlaybackInit("proof-of-work submission")
        }

        mappleLog("playback-session: pow-submit-result success=${tokenResponse.success} tokenPresent=${tokenResponse.token != null} elapsedMs=${(System.nanoTime() - submitStarted) / 1_000_000}")
        if (!tokenResponse.success || tokenResponse.token == null) {
            throw Exception("Playback init (with PoW) failed")
        }

        mappleLog("playback-session: token-issued path=pow")
        return tokenResponse.token
    }

    private fun Response.parsePlaybackInit(endpoint: String): PlaybackInitResponse {
        if (code == 401 || code == 403) {
            throw PlaybackSessionRejectedException(endpoint, code)
        }
        if (!isSuccessful) {
            throw IOException("$endpoint failed with HTTP $code")
        }
        return parseAs<PlaybackInitResponse>()
    }

    // ============================ Site session ============================

    private val siteSession by lazy { SiteSessionLoader(baseUrl, client) }
    private val sessionMutex = Mutex()

    @Volatile
    private var cachedSessionToken: String? = null

    @Volatile
    private var cachedSessionExpiry = 0L

    /**
     * Returns the site's session ("request") token. The token lasts hours, so it is cached and the
     * Turnstile check only runs when there is no valid one.
     */
    private suspend fun getRequestToken(): String = sessionMutex.withLock {
        cachedSessionToken?.takeIf { System.currentTimeMillis() < cachedSessionExpiry }?.also {
            mappleLog("session: cache-hit expiresInMs=${(cachedSessionExpiry - System.currentTimeMillis()).coerceAtLeast(0L)}")
        } ?: createSession().also {
            require(!it.token.isNullOrBlank()) { "Mapple returned an empty request token" }
            cachedSessionToken = it.token
            // WebView supplies milliseconds. For the API response, session lifetimes are
            // expected to be under 24 hours: values above one day in seconds are therefore
            // interpreted as milliseconds, while smaller values are interpreted as seconds.
            // This avoids treating ordinary millisecond lifetimes (for example, 6 hours) as
            // thousands of hours. Keep a hard upper bound so malformed values cannot pin a
            // rejected token in the cache for an unreasonable period.
            val rawExpiresIn = it.expiresIn ?: 21_600_000L
            val interpretedUnit = when {
                it.expiresInIsMilliseconds -> "milliseconds-webview"
                it.expiresIn == null -> "default-milliseconds"
                rawExpiresIn > 86_400L -> "milliseconds-api"
                else -> "seconds-api"
            }
            val expiresInMs = when (interpretedUnit) {
                "milliseconds-webview", "milliseconds-api", "default-milliseconds" -> rawExpiresIn
                else -> rawExpiresIn * 1_000L
            }.coerceIn(0L, MAX_SESSION_LIFETIME_MS)
            cachedSessionExpiry = System.currentTimeMillis() + (expiresInMs - SESSION_MARGIN_MS).coerceAtLeast(0L)
            mappleLog("session: cache-store unit=$interpretedUnit rawExpiresIn=$rawExpiresIn normalizedExpiresInMs=$expiresInMs effectiveLifetimeMs=${(cachedSessionExpiry - System.currentTimeMillis()).coerceAtLeast(0L)}")
        }.token!!
    }

    @Volatile
    private var diagStep = ""

    private suspend fun postSessionOrNull(): Response? = try {
        postSession()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        mappleLog("session: native POST transport-failed; falling back after retry type=${e::class.simpleName} message=${diagnosticError(e.message)}")
        null
    }

    private suspend fun postSession(): Response {
        diagStep = "POST /api/ui/session"
        val startedAt = System.nanoTime()
        val sessionHeaders = buildApiHeaders().newBuilder().set("Accept", "application/json").build()
        mappleLog("session: api-request-start endpoint=${diagnosticUrl("$baseUrl/api/ui/session")}")
        return credentialClient.post("$baseUrl/api/ui/session", sessionHeaders, EmptySessionRequest().toJsonRequestBody(customJson), ensureSuccess = false).also {
            mappleLog("session: api-response status=${it.code} contentType=${it.header("Content-Type")} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
        }
    }

    /** Loads the site once so it sets its session cookie in the shared cookie jar. */
    private suspend fun warmUpSiteCookie() {
        diagStep = "GET site page (warm-up)"
        val startedAt = System.nanoTime()
        mappleLog("session: warmup-start url=${diagnosticUrl(baseUrl)}")
        client.get(baseUrl, headers).use {
            mappleLog("session: warmup-response status=${it.code} contentType=${it.header("Content-Type")} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
        }
    }

    private suspend fun createSession(): RequestTokenResponse {
        val startedAt = System.nanoTime()
        mappleLog("session: create-start step=$diagStep")
        var response = postSessionOrNull()
        mappleLog("session: first call -> HTTP ${response?.code ?: "transport-failure"}")

        // A missing site cookie, or a transport failure before response headers, gets one
        // best-effort warm-up and one native retry. If either request still fails, WebView
        // recovery remains available instead of letting IOException escape this method.
        if (response == null || response.code == 401) {
            response?.close()
            try {
                warmUpSiteCookie()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("session: cookie warm-up failed; continuing to WebView recovery type=${e::class.simpleName} message=${diagnosticError(e.message)}")
            }
            response = postSessionOrNull()
            mappleLog("session: after warm-up -> HTTP ${response?.code ?: "transport-failure"}")
        }
        val responseCode = response?.code
        val parsed = if (responseCode == 200 && response != null) {
            try {
                response.use { it.parseAs<RequestTokenResponse>() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mappleLog("session: API response could not be decoded; falling back to WebView type=${e::class.simpleName}")
                null
            }
        } else {
            response?.close()
            null
        }
        if (parsed != null && !parsed.token.isNullOrBlank()) {
            mappleLog("session: api-token-parsed tokenPresent=true rawExpiresIn=${parsed.expiresIn ?: "default"} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            return parsed
        }
        mappleLog("session: API returned no usable token; falling back to WebView")
        diagStep = "page session (WebView)"

        // The site wants its browser check first. Let the real page run it in a WebView.
        mappleLog("session: fallback-to-webview previousHttp=$responseCode")
        val page = siteSession.load()
        mappleLog("session: page session received tokenPresent=${page.token.isNotBlank()} expiresAt=${page.expiresAtMs} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
        return RequestTokenResponse(
            token = page.token,
            expiresIn = (page.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L),
            expiresInIsMilliseconds = true,
        )
    }

    private suspend fun solvePow(challenge: String, difficulty: Int): String = withContext(Dispatchers.Default) {
        val digest = MessageDigest.getInstance("SHA-256")
        val challengeBytes = challenge.toByteArray(Charsets.UTF_8)
        val hash = ByteArray(32)
        var nonce = 0L
        val maxAttempts = 50_000_000L // Matched to Web Worker cap
        mappleLog("pow: start difficulty=$difficulty maxAttempts=$maxAttempts")

        while (nonce < maxAttempts) {
            if (nonce % 10_000L == 0L) {
                currentCoroutineContext().ensureActive()
            }

            digest.reset()
            digest.update(challengeBytes)
            digest.update(nonce.toString().toByteArray(Charsets.UTF_8))
            digest.digest(hash, 0, 32) // Writes into buffer without allocating

            if (countLeadingZeroBits(hash) >= difficulty) {
                mappleLog("pow: solved difficulty=$difficulty attempts=${nonce + 1}")
                return@withContext nonce.toString()
            }
            nonce++
        }
        mappleLog("pow: exhausted difficulty=$difficulty attempts=$maxAttempts")
        throw Exception("PoW solve exceeded max attempts (difficulty=$difficulty)")
    }

    private fun countLeadingZeroBits(bytes: ByteArray): Int {
        var count = 0
        for (byte in bytes) {
            val unsigned = byte.toInt() and 0xFF
            if (unsigned == 0) {
                count += 8
            } else {
                for (bit in 7 downTo 0) {
                    if (unsigned and (1 shl bit) != 0) {
                        return count
                    }
                    count++
                }
            }
        }
        return count
    }

    // ============================== Settings ==============================
    private val SharedPreferences.latestPref by preferences.delegate(PREF_LATEST_KEY, PREF_LATEST_DEFAULT)
    private val SharedPreferences.qualityPref by preferences.delegate(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
    private val SharedPreferences.subLangPref by preferences.delegate(PREF_SUB_KEY, PREF_SUB_DEFAULT)
    private val SharedPreferences.subLimitPref by preferences.delegate(PREF_SUB_LIMIT_KEY, PREF_SUB_LIMIT_DEFAULT)
    private val SharedPreferences.serverPref by preferences.delegate(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
    private val SharedPreferences.hostersPref by preferences.delegate(PREF_HOSTERS_KEY, DEFAULT_ENABLED_HOSTERS)
    private val SharedPreferences.tmdbKeyPref by preferences.delegate(PREF_TMDB_KEY_KEY, PREF_TMDB_KEY_DEFAULT)
    private val SharedPreferences.wyzieKeyPref by preferences.delegate(PREF_WYZIE_KEY_KEY, PREF_WYZIE_KEY_DEFAULT)

    private fun SharedPreferences.clearOldPrefs(): SharedPreferences {
        val savedServer = getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val migratedServer = if (savedServer == "Hades") {
            HOSTERS.firstOrNull { it.key == "s16" }?.name ?: PREF_SERVER_DEFAULT
        } else {
            HOSTERS.firstOrNull {
                savedServer == it.name.removePrefix("Server 1 - ")
            }?.name ?: savedServer.takeIf { it in ALL_HOSTER_NAMES } ?: PREF_SERVER_DEFAULT
        }

        val hasCurrentHosterSet = contains(PREF_HOSTERS_KEY)
        val oldHosterSet = getStringSet(LEGACY_PREF_HOSTERS_KEY, null)
        val sourceHosters = if (!hasCurrentHosterSet && oldHosterSet != null) {
            oldHosterSet.mapNotNull { oldName ->
                if (oldName == "Hades") {
                    HOSTERS.firstOrNull { it.key == "s16" }?.name
                } else {
                    HOSTERS.firstOrNull { it.name.removePrefix("Server 1 - ") == oldName }?.name
                        ?: oldName.takeIf { it in ALL_HOSTER_NAMES }
                }
            }.toSet()
        } else {
            getStringSet(PREF_HOSTERS_KEY, DEFAULT_ENABLED_HOSTERS).orEmpty()
        }
        val invalidHosters = sourceHosters.any { it !in ALL_HOSTER_NAMES }
        val serverFourName = EMBED_SERVERS.firstOrNull { it.number == 4 }?.name
        val serverFourMigrationApplied = getBoolean(PREF_SERVER_FOUR_MIGRATED_KEY, false)
        val migratedHosters = when {
            invalidHosters -> DEFAULT_ENABLED_HOSTERS
            !serverFourMigrationApplied && serverFourName != null -> sourceHosters + serverFourName
            else -> sourceHosters
        }

        edit().apply {
            if ((!hasCurrentHosterSet && oldHosterSet != null) || invalidHosters || migratedHosters != sourceHosters) {
                putStringSet(PREF_HOSTERS_KEY, migratedHosters)
            }
            putBoolean(PREF_SERVER_FOUR_MIGRATED_KEY, true)
            if (savedServer != migratedServer) putString(PREF_SERVER_KEY, migratedServer)
        }.apply()
        return this
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LATEST_KEY,
            title = "Preferred 'Latest' Page",
            entries = listOf("Movies", "TV Shows"),
            entryValues = listOf("movie", "tv"),
            default = PREF_LATEST_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = QUALITY_ENTRIES,
            entryValues = QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_SUB_KEY,
            title = "Preferred Subtitle Language",
            entries = SUB_LANGS.map { it.second },
            entryValues = SUB_LANGS.map { it.first },
            default = PREF_SUB_DEFAULT,
            summary = "%s",
        )

        screen.addEditTextPreference(
            key = PREF_SUB_LIMIT_KEY,
            title = "Subtitle Search Limit",
            summary = "Limit the number of subtitles fetched.\nCurrent: ${preferences.subLimitPref}",
            getSummary = { "Limit the number of subtitles fetched.\nCurrent: $it" },
            default = PREF_SUB_LIMIT_DEFAULT,
            inputType = InputType.TYPE_CLASS_NUMBER,
            onChange = { _, newValue ->
                val newAmount = newValue.toIntOrNull()
                (newAmount != null && newAmount >= 0)
            },
        )

        screen.addEditTextPreference(
            key = PREF_TMDB_KEY_KEY,
            title = "Custom TMDB API Key",
            summary = "Overrides the built-in TMDB API key. Leave blank to use the default.\n" +
                "Status: ${if (preferences.tmdbKeyPref.isBlank()) "Using default key" else "Using custom key"}",
            getSummary = {
                "Overrides the built-in TMDB API key. Leave blank to use the default.\n" +
                    "Status: ${if (it.isBlank()) "Using default key" else "Using custom key"}"
            },
            default = PREF_TMDB_KEY_DEFAULT,
            inputType = InputType.TYPE_CLASS_TEXT,
            onChange = { _, _ -> true },
        )

        screen.addEditTextPreference(
            key = PREF_WYZIE_KEY_KEY,
            title = "Custom Wyzie API Key",
            summary = "Overrides the built-in subtitle API key. Leave blank to use the default.\n" +
                "Status: ${if (preferences.wyzieKeyPref.isBlank()) "Using default key" else "Using custom key"}",
            getSummary = {
                "Overrides the built-in subtitle API key. Leave blank to use the default.\n" +
                    "Status: ${if (it.isBlank()) "Using default key" else "Using custom key"}"
            },
            default = PREF_WYZIE_KEY_DEFAULT,
            inputType = InputType.TYPE_CLASS_TEXT,
            onChange = { _, _ -> true },
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Default / First-choice Server",
            entries = ALL_HOSTER_LABELS,
            entryValues = ALL_HOSTER_NAMES,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )

        screen.addSetPreference(
            key = PREF_HOSTERS_KEY,
            title = "Enable/Disable Hosts",
            summary = "Choose which servers are available. All servers are enabled by default.",
            entries = ALL_HOSTER_LABELS,
            entryValues = ALL_HOSTER_NAMES,
            default = DEFAULT_ENABLED_HOSTERS,
        )
    }

    // ============================= Utilities ==============================
    private fun parseMediaPage(response: Response): AnimesPage {
        val pageDto = response.parseAs<PageDto<MediaItemDto>>()
        val hasNextPage = pageDto.page < pageDto.totalPages
        val animeList = pageDto.results.map { it.toSAnime() }
        return AnimesPage(animeList, hasNextPage)
    }

    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException("Not used")
    override fun animeDetailsRequest(anime: SAnime): Request = throw UnsupportedOperationException("Not used")
    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException("Not used")
    override fun hosterListParse(response: Response): List<Hoster> = throw UnsupportedOperationException("Not used")
    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException("Not used")
    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException("Not used")
    override fun relatedAnimeListRequest(anime: SAnime): Request = throw UnsupportedOperationException("Not used")
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = throw UnsupportedOperationException("Not used")
    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException("Not used")
    override fun seasonListParse(response: Response): List<SAnime> = throw UnsupportedOperationException("Not used")
    override fun videoListParse(response: Response, hoster: Hoster): List<Video> = throw UnsupportedOperationException("Not used")

    companion object {
        private val dateFormat get() = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        private val animeUrlRegex = Regex("""/(tv|movie)/(\d+)""")

        private const val TMDB_API_KEY = BuildConfig.TMDB_API

        private const val WYZIE_API_KEY = BuildConfig.WYZIE_API

        private const val PREF_LATEST_KEY = "pref_latest"
        private const val PREF_LATEST_DEFAULT = "movie"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "auto"
        private val QUALITY_ENTRIES = listOf("Auto (Highest Available)", "2160p (4k)", "1080p", "720p", "480p", "360p")
        private val QUALITY_VALUES = listOf("auto", "2160", "1080", "720", "480", "360")
        private val RESOLUTION_REGEX = Regex("(2160|1440|1080|720|576|480|360|240)\\s*p?", RegexOption.IGNORE_CASE)
        private val SERVER_NUMBER_REGEX = Regex("Server\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private const val MAX_AUTO_FALLBACKS = 7

        private const val PREF_SUB_KEY = "pref_sub"
        private const val PREF_SUB_DEFAULT = "en"

        private const val PREF_SUB_LIMIT_KEY = "pref_sub_limit"
        private const val PREF_SUB_LIMIT_DEFAULT = "35"
        private const val PREF_TMDB_KEY_KEY = "pref_tmdb_key"
        private const val PREF_TMDB_KEY_DEFAULT = ""

        private const val PREF_WYZIE_KEY_KEY = "pref_wyzie_key"
        private const val PREF_WYZIE_KEY_DEFAULT = ""
        private const val SESSION_MARGIN_MS = 5 * 60 * 1000L
        private const val MAX_SESSION_LIFETIME_MS = 24 * 60 * 60 * 1000L
        private const val MPD_SNIFF_BYTES = 16_384
        private val MPD_ROOT_REGEX = Regex("<MPD(?:\\s|>)", RegexOption.IGNORE_CASE)
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36"

        // Server 1 = Mapple's own player (4k/1080p). Its sources carry Greek names.
        private class HosterEntry(val name: String, val key: String) {
            val label: String get() = name.replaceFirst("Server 1 - ", "Server 1 (Mapple 4k/1080p) - ")
        }

        private val HOSTERS = listOf(
            "Zeus" to "mapple",
            "Poseidon" to "s25",
            "Athena" to "s2",
            "Astraeus" to "s28",
            "Prometheus" to "s10",
            "Apollo" to "s19",
            "Hera" to "s4",
            "Persephone" to "s12",
            "Aphrodite" to "s6",
            "Demeter" to "s7",
            "Dionysus" to "s8",
            "Ares" to "s16",
        ).map { (god, key) -> HosterEntry("Server 1 - $god", key) }

        // Remaining numbered servers use third-party embed players, with the site's own descriptions.
        // Server 3 serves DASH (an MPD manifest plus fragmented media segments).
        // Embed manifests are validated by content before selecting the HLS or DASH extractor.
        private class EmbedServer(val number: Int, val description: String, val baseUrl: String) {
            val name: String get() = "Server $number - $description"
        }

        private val EMBED_SERVERS = listOf(
            EmbedServer(2, "Most reliable", "https://www.vidfast.pro/"),
            EmbedServer(3, "Fast", "https://vidlink.pro/"),
            EmbedServer(4, "May have 4k", "https://player.videasy.net/"),
            EmbedServer(5, "Backup", "https://vidsrc.cc/v3/embed/"),
            EmbedServer(6, "Multi-audio", "https://vixsrc.to/"),
        )

        private const val EMBED_PREFIX = "embed|"
        private val VIXSRC_PLAYLIST_HOSTS = setOf("vixsrc.to", "vixcloud.co", "www.vixcloud.co", "vixcloud.cc", "www.vixcloud.cc")
        private val VIXSRC_CAN_PLAY_FHD_REGEX = Regex("""window\.canPlayFHD\s*=\s*(\w+)""")
        private val VIXSRC_SERVERS_REGEX = Regex("""\{\s*"name"\s*:\s*"([^"]+)"\s*,\s*"active"\s*:\s*([^,]+)\s*,\s*"url"\s*:\s*"([^"]+)"\s*\}""")
        private const val VIDLINK_BASE_URL = "https://vidlink.pro"
        private const val VIDLINK_ENCRYPTION_URL = "https://enc-dec.app/api/enc-vidlink"
        private const val VIDLINK_DASH_HOST = "sacdn.hakunaymatata.com"
        private const val VIDLINK_COOKIE_SCOPE_HEADER = "X-Mapple-VidLink-Cookie-Scope"
        private fun isVidLinkCookieOrigin(url: HttpUrl): Boolean = url.isHttps && url.host == VIDLINK_DASH_HOST && url.port == 443
        private const val VIDFAST_BASE_URL = "https://vidfast.vc"
        private const val VIDFAST_DECRYPTION_BASE = "https://enc-dec.app/api"
        private const val VIDEASY_API_BASE = "https://api.speedracelight.com"
        private const val VIDEASY_DECRYPTION_URL = "https://enc-dec.app/api/dec-videasy"
        private val VIDEASY_BACKEND_PROFILES = listOf(
            // Current Videasy routes. CDN is the Yoru/4K-capable lane; the other
            // providers are independent fallbacks on the same seed/API host.
            VideasyBackendProfile(VIDEASY_API_BASE, "cdn", "sources-with-title", "https://player.videasy.net"),
            VideasyBackendProfile(VIDEASY_API_BASE, "m4uhd", "sources-with-title", "https://player.videasy.net"),
            VideasyBackendProfile(VIDEASY_API_BASE, "vsrc", "sources-with-title", "https://player.videasy.net"),
        )

        private val ALL_HOSTER_NAMES = HOSTERS.map { it.name } + EMBED_SERVERS.map { it.name }
        private val ALL_HOSTER_LABELS = HOSTERS.map { it.label } + EMBED_SERVERS.map { it.name }

        // Every server is enabled by default. Preferred Server only sets the first-choice
        // server; users can still change that choice and independently disable any servers.
        private val DEFAULT_ENABLED_HOSTERS = ALL_HOSTER_NAMES.toSet()

        private const val PREF_SERVER_KEY = "preferred_server_v1"
        private val PREF_SERVER_DEFAULT = HOSTERS.first().name

        private const val PREF_HOSTERS_KEY = "hoster_selection_v3"
        private const val LEGACY_PREF_HOSTERS_KEY = "hoster_selection"
        private const val PREF_SERVER_FOUR_MIGRATED_KEY = "pref_server_four_migrated_v1"

        private val SUB_LANGS = listOf(
            Pair("ar", "Arabic"),
            Pair("bn", "Bengali"),
            Pair("zh", "Chinese"),
            Pair("en", "English"),
            Pair("fr", "French"),
            Pair("de", "German"),
            Pair("hi", "Hindi"),
            Pair("id", "Indonesian"),
            Pair("it", "Italian"),
            Pair("ja", "Japanese"),
            Pair("ko", "Korean"),
            Pair("fa", "Persian"),
            Pair("pt", "Portuguese"),
            Pair("ru", "Russian"),
            Pair("es", "Spanish"),
            Pair("tr", "Turkish"),
            Pair("ur", "Urdu"),
            Pair("vi", "Vietnamese"),
        )
    }
}
