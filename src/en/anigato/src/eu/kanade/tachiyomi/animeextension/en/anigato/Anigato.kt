package eu.kanade.tachiyomi.animeextension.en.anigato

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8ServerManager
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Anigato :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)
        .addInterceptor(selfPlaylistInterceptor())

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("Accept", "application/json, text/plain, */*")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val m3u8Server by lazy { M3u8ServerManager(client) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchFeed("popular", page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchFeed("recent", page)

    private suspend fun fetchFeed(kind: String, page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = "$baseUrl/api/catalog/feed".toHttpUrl().newBuilder()
            .addQueryParameter("kind", kind)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .build()
        val dto = client.newCall(GET(url, headers)).execute().use { it.parseAs<CatalogResponseDto>(json) }
        val animes = dto.media.orEmpty().map { it.toSAnime(titlePref()) }
        AnimesPage(animes, dto.hasNextPage ?: false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val sort = filters.filterIsInstance<Filters.SortFilter>().firstOrNull()?.toUriPart()
            ?.takeIf { it.isNotEmpty() } ?: "POPULARITY_DESC"
        val format = filters.filterIsInstance<Filters.FormatFilter>().firstOrNull()?.toUriPart().orEmpty()
        val status = filters.filterIsInstance<Filters.StatusFilter>().firstOrNull()?.toUriPart().orEmpty()
        val season = filters.filterIsInstance<Filters.SeasonFilter>().firstOrNull()?.toUriPart().orEmpty()
        val year = filters.filterIsInstance<Filters.YearFilter>().firstOrNull()?.state?.trim().orEmpty()
        val genres = filters.filterIsInstance<Filters.GenreFilter>().firstOrNull()?.getIncluded().orEmpty()

        val url = "$baseUrl/api/catalog/search".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            if (genres.isNotEmpty()) addQueryParameter("genres", genres.joinToString(","))
            if (season.isNotEmpty()) addQueryParameter("season", season)
            if (year.isNotEmpty()) addQueryParameter("year", year)
            if (format.isNotEmpty()) addQueryParameter("format", format)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
            addQueryParameter("perPage", PER_PAGE.toString())
        }.build()

        val dto = client.newCall(GET(url, headers)).execute().use { it.parseAs<CatalogResponseDto>(json) }
        val animes = dto.media.orEmpty().map { it.toSAnime(titlePref()) }
        AnimesPage(animes, dto.hasNextPage ?: false)
    }

    override fun getFilterList(): AnimeFilterList = Filters.build()

    // ==================== Anime Details & Episodes ========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        coroutineScope {
            val id = anime.url.trim('/')

            val detailsDeferred = async {
                runCatching {
                    client.newCall(GET("$baseUrl/api/catalog/anime/$id", headers))
                        .execute().use { it.parseAs<AnimeMediaDto>(json) }
                }.getOrNull()
            }

            val episodesDeferred = if (fetchEpisodes) {
                async {
                    val epUrl = "$baseUrl/api/episodes/$id".toHttpUrl().newBuilder()
                        .addQueryParameter("title", anime.title)
                        .build()
                    runCatching {
                        client.newCall(GET(epUrl, headers)).execute().use { it.parseAs<EpisodesResponseDto>(json) }
                    }.getOrNull()
                }
            } else {
                null
            }

            val details = detailsDeferred.await()

            val updatedAnime = if (fetchDetails) {
                details?.toSAnime(titlePref()) ?: SAnime.create().apply {
                    url = anime.url
                    title = anime.title
                    thumbnail_url = anime.thumbnail_url
                }
            } else {
                null
            }

            val updatedEpisodes = if (fetchEpisodes) {
                val epList = episodesDeferred?.await()?.episodes.orEmpty()
                if (epList.isNotEmpty()) {
                    epList.mapIndexed { idx, ep ->
                        val num = ep.number ?: (idx + 1).toFloat()
                        val numInt = num.toInt()
                        val numStr = if (num == numInt.toFloat()) numInt.toString() else num.toString()
                        val epTitle = ep.title?.trim().orEmpty()
                        SEpisode.create().apply {
                            episode_number = num
                            name = if (epTitle.isNotBlank() && !epTitle.equals("Episode $numStr", ignoreCase = true)) {
                                "Episode $numStr: $epTitle"
                            } else {
                                "Episode $numStr"
                            }
                            date_upload = parseIsoDate(ep.airDate)
                            url = json.encodeToString(
                                EpisodeData(
                                    id = id,
                                    number = numStr,
                                    title = anime.title,
                                ),
                            )
                        }
                    }.reversed()
                } else {
                    val count = details?.episodes ?: 0
                    if (count <= 0) {
                        emptyList()
                    } else {
                        (count downTo 1).map { epNum ->
                            SEpisode.create().apply {
                                episode_number = epNum.toFloat()
                                name = "Episode $epNum"
                                url = json.encodeToString(
                                    EpisodeData(
                                        id = id,
                                        number = epNum.toString(),
                                        title = anime.title,
                                    ),
                                )
                            }
                        }
                    }
                }
            } else {
                null
            }

            SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val data = runCatching { episode.url.parseAs<EpisodeData>(json) }.getOrNull()
            ?: return@withContext emptyList()

        val audioPref = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val modes = when (audioPref) {
            "sub" -> listOf("sub")
            "dub" -> listOf("dub")
            "dub_first" -> listOf("dub", "sub")
            else -> listOf("sub", "dub")
        }

        // Group sub & dub streams under one Hoster per server so servers don't appear twice
        val grouped = linkedMapOf<String, MutableList<HosterStreamData>>()
        for (mode in modes) {
            val watchUrl = "$baseUrl/api/watch/${data.id}/$mode/${data.number}".toHttpUrl().newBuilder()
                .addQueryParameter("title", data.title)
                .build()

            val watchDto = runCatching {
                client.newCall(GET(watchUrl, headers)).execute().use { it.parseAs<WatchResponseDto>(json) }
            }.getOrNull() ?: continue

            for (stream in watchDto.streams.orEmpty()) {
                val rawUrl = stream.url?.takeIf { it.isNotBlank() } ?: continue
                val absUrl = toAbsoluteUrl(rawUrl)
                val serverLabel = stream.name?.takeIf { it.isNotBlank() }
                    ?: stream.serverName?.takeIf { it.isNotBlank() }
                    ?: "Server"
                val key = serverLabel.lowercase()

                grouped.getOrPut(key) { mutableListOf() }.add(
                    HosterStreamData(
                        displayName = serverLabel,
                        audio = mode.uppercase(),
                        url = absUrl,
                        headers = stream.headers,
                        subtitles = stream.subtitles.orEmpty(),
                    ),
                )
            }
        }

        grouped.values.map { entries ->
            val hosterName = entries.first().displayName
            Hoster(
                hosterName = hosterName,
                hosterUrl = json.encodeToString(HosterData(streams = entries)),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = runCatching { hoster.hosterUrl.parseAs<HosterData>(json) }.getOrNull()
            ?: return emptyList()

        val includeMachineSubs = preferences.getBoolean(PREF_MACHINE_SUBS_KEY, false)
        val allVideos = mutableListOf<Video>()

        for (entry in data.streams) {
            if (entry.url.isBlank()) continue

            val tracks = entry.subtitles
                .filter { includeMachineSubs || it.machine != true }
                .mapNotNull { sub ->
                    val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val label = sub.label?.takeIf { it.isNotBlank() }
                        ?: sub.lang?.takeIf { it.isNotBlank() }
                        ?: "Subtitle"
                    Track(toAbsoluteUrl(subUrl), label)
                }

            val streamHeadersBuilder = headers.newBuilder()
            entry.headers?.forEach { (k, v) ->
                streamHeadersBuilder.set(k, v)
            }
            val streamHeaders = streamHeadersBuilder.build()

            val audioPrefix = entry.audio.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
            val extracted = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = entry.url,
                    referer = "$baseUrl/",
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    subtitleList = tracks,
                    videoNameGen = { quality -> "$audioPrefix$quality" },
                )
            }.getOrDefault(emptyList())

            val videos = extracted.ifEmpty {
                listOf(
                    Video(
                        videoUrl = entry.url,
                        videoTitle = "${audioPrefix}Auto",
                        headers = streamHeaders,
                        subtitleTracks = tracks,
                    ),
                )
            }

            // /api/stream/proxy serves segments with fake 252-byte PNG headers that break ExoPlayer
            val finalVideos = if (entry.url.contains("/api/stream/")) {
                videos.viaLocalProxy("$baseUrl/")
            } else {
                videos
            }
            allVideos.addAll(finalVideos)
        }

        return allVideos.sortVideos()
    }

    private fun List<Video>.viaLocalProxy(referer: String): List<Video> {
        if (isEmpty()) return this
        runCatching { if (!m3u8Server.isRunning()) m3u8Server.startServer() }
        if (!m3u8Server.isRunning()) return this

        val userAgent = headers["User-Agent"]
        return map { video ->
            val proxied = runCatching {
                m3u8Server.processM3u8Url(video.videoUrl, referer, userAgent)
            }.getOrNull() ?: return@map video

            Video(
                videoUrl = proxied,
                videoTitle = video.videoTitle,
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val audioPref = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val preferDub = audioPref == "dub" || audioPref == "dub_first"

        return sortedWith(
            compareByDescending<Video> { video ->
                if (preferDub) {
                    video.videoTitle.startsWith("[DUB]")
                } else {
                    video.videoTitle.startsWith("[SUB]")
                }
            }.thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) },
        )
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred audio",
            entries = listOf("Sub & Dub (Sub first)", "Sub & Dub (Dub first)", "Sub only", "Dub only"),
            entryValues = listOf("both", "dub_first", "sub", "dub"),
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TITLE_KEY,
            title = "Preferred title language",
            entries = listOf("English", "Romaji", "Native"),
            entryValues = listOf("english", "romaji", "native"),
            default = PREF_TITLE_DEFAULT,
            summary = "%s",
        )
        screen.addSwitchPreference(
            key = PREF_MACHINE_SUBS_KEY,
            title = "Include machine-translated subtitles",
            summary = "Show auto-translated subtitle tracks in addition to human-authored ones",
            default = false,
        )
    }

    // ============================== Helpers ===============================

    private fun selfPlaylistInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isSuccessful || !request.url.encodedPath.endsWith("/master.m3u8")) {
            return@Interceptor response
        }

        val body = response.body
        val contentType = body.contentType()
        val rawText = body.string()
        if (!rawText.startsWith(SELFP1_PREFIX)) {
            return@Interceptor response.newBuilder()
                .body(rawText.toResponseBody(contentType))
                .build()
        }

        val decrypted = runCatching {
            decryptSelfPlaylist(rawText, request.url)
        }.getOrNull() ?: rawText

        val outType = if (decrypted.startsWith("#EXTM3U")) {
            "application/vnd.apple.mpegurl".toMediaType()
        } else {
            contentType
        }

        response.newBuilder()
            .body(decrypted.toResponseBody(outType))
            .build()
    }

    private fun decryptSelfPlaylist(payload: String, url: HttpUrl): String {
        val token = url.queryParameter("t").orEmpty()
        val raw = Base64.decode(payload.removePrefix(SELFP1_PREFIX), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        require(raw.size >= 28) { "SELFP1 payload truncated" }

        val keyBytes = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            doFinal("selfplay|${url.encodedPath}".toByteArray(Charsets.UTF_8))
        }

        val iv = raw.copyOfRange(0, 12)
        val ciphertext = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        }
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun titlePref(): String = preferences.getString(PREF_TITLE_KEY, PREF_TITLE_DEFAULT) ?: PREF_TITLE_DEFAULT

    private fun toAbsoluteUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$baseUrl$url"
        else -> "$baseUrl/$url"
    }

    private fun parseIsoDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            ISO_DATE_FORMAT.get()?.parse(raw)?.time ?: 0L
        }.getOrDefault(0L)
    }

    companion object {
        private const val PER_PAGE = 24
        private const val SELFP1_PREFIX = "SELFP1."

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "both"

        private const val PREF_TITLE_KEY = "pref_title"
        private const val PREF_TITLE_DEFAULT = "english"

        private const val PREF_MACHINE_SUBS_KEY = "pref_machine_subs"

        private val ISO_DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }
    }
}

// ==============================================================================
// DTOs
// ==============================================================================

@Serializable
data class CatalogResponseDto(
    val media: List<AnimeMediaDto>? = null,
    val hasNextPage: Boolean? = null,
)

@Serializable
data class AnimeMediaDto(
    val id: Int? = null,
    val title: TitleDto? = null,
    val coverImage: CoverImageDto? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val format: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val genres: List<String>? = null,
    val studios: StudiosDto? = null,
) {
    fun toSAnime(titlePref: String): SAnime = SAnime.create().apply {
        url = (this@AnimeMediaDto.id ?: 0).toString()
        title = this@AnimeMediaDto.title?.pick(titlePref) ?: ""
        thumbnail_url = coverImage?.extraLarge
            ?: coverImage?.large
            ?: coverImage?.medium
            ?: bannerImage
        description = this@AnimeMediaDto.description?.let {
            Jsoup.parse(it).text().trim()
        }
        genre = genres?.joinToString()
        author = studios?.nodes?.mapNotNull { it.name?.takeIf(String::isNotBlank) }?.joinToString()
        status = when (this@AnimeMediaDto.status?.uppercase()) {
            "RELEASING", "HIATUS" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        fetch_type = FetchType.Episodes
    }
}

@Serializable
data class TitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
    val userPreferred: String? = null,
) {
    fun pick(pref: String): String = when (pref) {
        "romaji" -> romaji ?: english ?: userPreferred ?: native ?: ""
        "native" -> native ?: romaji ?: english ?: userPreferred ?: ""
        else -> english ?: romaji ?: userPreferred ?: native ?: ""
    }
}

@Serializable
data class CoverImageDto(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
)

@Serializable
data class StudiosDto(
    val nodes: List<StudioNodeDto>? = null,
)

@Serializable
data class StudioNodeDto(
    val name: String? = null,
)

@Serializable
data class EpisodesResponseDto(
    val success: Boolean? = null,
    val episodes: List<EpisodeDto>? = null,
)

@Serializable
data class EpisodeDto(
    val id: String? = null,
    val number: Float? = null,
    val title: String? = null,
    val airDate: String? = null,
)

@Serializable
data class EpisodeData(
    val id: String = "",
    val number: String = "",
    val title: String = "",
)

@Serializable
data class WatchResponseDto(
    val success: Boolean? = null,
    val streams: List<StreamDto>? = null,
)

@Serializable
data class StreamDto(
    val serverName: String? = null,
    val name: String? = null,
    val url: String? = null,
    val headers: Map<String, String>? = null,
    val subtitles: List<SubtitleDto>? = null,
)

@Serializable
data class SubtitleDto(
    val url: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val machine: Boolean? = null,
)

@Serializable
data class HosterStreamData(
    val displayName: String = "",
    val audio: String = "",
    val url: String = "",
    val headers: Map<String, String>? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
)

@Serializable
data class HosterData(
    val streams: List<HosterStreamData> = emptyList(),
)
