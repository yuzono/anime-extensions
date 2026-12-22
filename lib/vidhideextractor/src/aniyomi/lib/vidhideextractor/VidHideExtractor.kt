package aniyomi.lib.vidhideextractor

import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.lib.autoUnpacker
import keiyoushi.utils.UrlUtils
import keiyoushi.utils.decodeHex
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toHex
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class VidHideExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    // Callers may use short timeouts to give up on a dead host, but a slow segment mustn't stop playback
    private val streamClient by lazy {
        client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    /**
     * @param sortAudio puts the audio track to play by default first. The order can't be changed
     * afterwards, because the audio of a video that is played as DASH is part of its manifest.
     * @param keepUrl picks the videos to return by their own url, which one that is played as DASH no longer has.
     */
    suspend fun videosFromUrl(
        url: String,
        sortAudio: (List<Track>) -> List<Track> = { it },
        keepUrl: (String) -> Boolean = { true },
        videoNameGen: (String) -> String = { quality -> "VidHide - $quality" },
    ): List<Video> = extractVideos(url, videoNameGen)
        .filter { keepUrl(it.videoUrl) }
        .parallelMap { it.seekable(sortAudio) }

    /**
     * The newer player serves fMP4 HLS with separate audio, which the app's FFmpeg can't resume after a
     * seek, so such a video is played as DASH. Nothing but its playlist is fetched before it is played.
     */
    private suspend fun Video.seekable(sortAudio: (List<Track>) -> List<Track>): Video {
        if (audioTracks.isEmpty()) return this
        val audio = sortAudio(audioTracks)
        val videoHeaders = headers ?: this@VidHideExtractor.headers
        val isFmp4 = try {
            client.newCall(GET(videoUrl, videoHeaders)).awaitSuccess().use { "#EXT-X-MAP:" in it.body.string() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        return Video(
            videoUrl = if (isFmp4) HlsDashServer.register(streamClient, videoHeaders, videoUrl, audio) else videoUrl,
            videoTitle = videoTitle,
            headers = videoHeaders,
            subtitleTracks = subtitleTracks,
            audioTracks = if (isFmp4) emptyList() else audio,
        )
    }

    private suspend fun extractVideos(url: String, videoNameGen: (String) -> String): List<Video> {
        val response = client.newCall(GET(url, headers)).awaitSuccess()
        val playerUrl = response.request.url
        val script = response.useAsJsoup()
            .select("script")
            .find { it.html().contains("eval(function(p,a,c,k,e,d)") }
            ?.html()
            ?.let(::autoUnpacker)
            ?: return videosFromPlayerApi(playerUrl, videoNameGen)

        val playlists = extractVideoUrl(script, url)
        val subtitleList = extractSubtitles(script, url)

        return playlists.parallelCatchingFlatMap { videoUrl ->
            playlistUtils.extractFromHls(
                videoUrl,
                referer = url,
                videoNameGen = videoNameGen,
                subtitleList = subtitleList,
            )
        }
    }

    private fun extractVideoUrl(script: String, baseUrl: String): List<String> = sourceRegex
        .findAll(script).mapNotNull {
            UrlUtils.fixUrl(it.groupValues[1], baseUrl)
        }.toList()

    private fun extractSubtitles(script: String, baseUrl: String): List<Track> = try {
        val subtitleStr = script
            .substringAfter("tracks")
            .substringAfter("[")
            .substringBefore("]")
        json.decodeFromString<List<TrackDto>>("[$subtitleStr]")
            .filter { it.kind.equals("captions", true) }
            .mapNotNull {
                UrlUtils.fixUrl(it.file, baseUrl)?.let { url ->
                    Track(url, it.label ?: "")
                }
            }
    } catch (_: SerializationException) {
        emptyList()
    }

    // EarnVids embeds now redirect to a player page that loads its streams from an API: the file
    // slug goes in AES-encrypted, and the stream urls come back AES-encrypted in `x-tracking`.
    private suspend fun videosFromPlayerApi(playerUrl: HttpUrl, videoNameGen: (String) -> String): List<Video> {
        val slug = playerUrl.pathSegments.lastOrNull(String::isNotEmpty) ?: return emptyList()
        val host = playerUrl.host
        val origin = "${playerUrl.scheme}://$host"
        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .set("Referer", playerUrl.toString())
            .build()

        val token = aes(Cipher.ENCRYPT_MODE, host, slug.toByteArray()).toHex()
        val stream = try {
            val tracking = client.newCall(GET("$origin/api/stream/tracking?c=$token&transport=body", apiHeaders))
                .await()
                .use { if (it.isSuccessful) it.header("x-tracking") else null }
                ?: return emptyList()
            aes(Cipher.DECRYPT_MODE, host, tracking.decodeHex())
                .toString(Charsets.UTF_8)
                .parseAs<TrackingDto>()
                .stream
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }

        // The `tiktok` and `tiktok_alt` playlists serve MPEG-TS segments behind an image header,
        // which the app's player can't read, so only the plain sources are kept
        val hlsUrl = stream.hls?.takeIf(String::isNotBlank)
        val directUrl = stream.direct?.takeIf { it.toHttpUrlOrNull() != null && it != hlsUrl }
        if (hlsUrl == null && directUrl == null) return emptyList()

        val subtitleList = try {
            client.newCall(GET("$origin/api/stream?s=$slug", apiHeaders)).await()
                .use { response ->
                    if (!response.isSuccessful) return@use emptyList()
                    response.parseAs<StreamInfoDto>().data?.subtitles.orEmpty()
                }
                .mapNotNull { sub ->
                    UrlUtils.fixUrl(sub.url, origin)?.let { Track(it, sub.label ?: sub.lang ?: "") }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val referer = "$origin/"
        val hlsVideos = hlsUrl?.let { url ->
            try {
                // The playlist is fetched with blocking calls
                withContext(Dispatchers.IO) {
                    playlistUtils.extractFromHls(
                        url,
                        referer = referer,
                        videoNameGen = { quality -> videoNameGen("$quality (hls)") },
                        subtitleList = subtitleList,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }.orEmpty()
        // A direct file is played as is: fetching it here, as for a playlist, would download the video
        val directVideos = directUrl?.let { url ->
            listOf(
                Video(
                    videoUrl = url,
                    videoTitle = videoNameGen("Direct"),
                    headers = playlistUtils.generateMasterHeaders(headers, referer),
                    subtitleTracks = subtitleList,
                ),
            )
        }.orEmpty()
        return hlsVideos + directVideos
    }

    // The player derives the key from fixed code points, which fill the whole key, and the IV
    // from fixed code points followed by the hex of the player's host name.
    private fun aes(mode: Int, host: String, input: ByteArray): ByteArray {
        val iv = (IV_PREFIX + host.toHex()).take(32).padEnd(32, '0')
        return Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(mode, SecretKeySpec(KEY.decodeHex(), "AES"), IvParameterSpec(iv.decodeHex()))
        }.doFinal(input)
    }

    @Serializable
    private data class TrackDto(
        val file: String,
        val kind: String,
        val label: String? = null,
    )

    @Serializable
    private class StreamInfoDto(val data: StreamDataDto? = null)

    @Serializable
    private class StreamDataDto(val subtitles: List<SubtitleDto> = emptyList())

    @Serializable
    private class SubtitleDto(
        val url: String,
        val label: String? = null,
        val lang: String? = null,
    )

    @Serializable
    private class TrackingDto(val stream: StreamDto)

    @Serializable
    private class StreamDto(
        val hls: String? = null,
        val direct: String? = null,
    )

    companion object {
        // Capture both `https://domain/master.m3u8?query` and `/domain/master.m3u8?query`
        private val sourceRegex = Regex(""""((?:https?:/)?/[^"]*m3u8[^"]*)"""")

        private const val KEY = "1d54a1d53c1d56e1d6811d53c1d6831d"
        private const val IV_PREFIX = "1f5101f5dd1f5111f6aa1f6e126a1"
    }
}
