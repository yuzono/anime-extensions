package aniyomi.lib.vidaraextractor

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody

/**
 * Extracts the HLS streams of a Vidara embed (`https://vidara.to/e/<filecode>`, also served from
 * `vidara.so`, `gasobni.com` and sites' own domains such as `abjav.xyz`, with `/e/` or `/v/` paths).
 *
 * @param client the client used for the API and playlist requests.
 * @param headers the source's headers, sent with every request.
 */
class VidaraExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    /**
     * Returns the videos of the embed at [url], with the subtitles the player lists, or an empty
     * list if the file is gone or no mirror answers.
     *
     * @param videoNameGen builds each video's title from its quality.
     */
    suspend fun videosFromUrl(
        url: String,
        videoNameGen: (String) -> String = { quality -> "Vidara - $quality" },
    ): List<Video> {
        val embedUrl = url.toHttpUrlOrNull() ?: return emptyList()
        val segments = embedUrl.pathSegments.filter(String::isNotEmpty)
        val prefixIndex = segments.indexOfFirst { it == "e" || it == "v" }
        val fileCode = (if (prefixIndex >= 0) segments.getOrNull(prefixIndex + 1) else segments.lastOrNull())
            ?: return emptyList()
        val body = StreamRequest(fileCode, "web").toJsonRequestBody()

        // The embed's own host serves the API; the others answer for the same file codes
        val hosts = listOf(embedUrl.host, *MIRRORS).distinct()
        for (host in hosts) {
            videosFromOrigin("https://$host", url, body, videoNameGen).ifEmpty { null }?.let { return it }
        }

        // Some embed pages name another host for the API
        val mirrorOrigin = mirrorOrigin(url)?.takeIf { it.toHttpUrlOrNull()?.host !in hosts } ?: return emptyList()
        return videosFromOrigin(mirrorOrigin, url, body, videoNameGen)
    }

    private suspend fun videosFromOrigin(
        origin: String,
        url: String,
        body: RequestBody,
        videoNameGen: (String) -> String,
    ): List<Video> {
        val apiHeaders = headers.newBuilder()
            .set("Referer", url)
            .set("Origin", origin)
            .build()

        return try {
            val stream = client.post("$origin/api/stream", apiHeaders, body).parseAs<StreamResponse>()
            val playlistUrl = stream.streamingUrl?.takeIf(String::isNotBlank) ?: return emptyList()
            // PlaylistUtils returns any URL it can't parse as a video, so a dead playlist is
            // rejected here to let the next mirror answer
            if (!isPlaylist(playlistUrl, origin)) return emptyList()
            // The playlist is fetched with blocking calls
            withContext(Dispatchers.IO) {
                playlistUtils.extractFromHls(
                    playlistUrl,
                    referer = "$origin/",
                    videoNameGen = videoNameGen,
                    subtitleList = stream.subtitles.orEmpty().mapNotNull { it.toTrack() },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun isPlaylist(playlistUrl: String, origin: String): Boolean {
        val playlistHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()
        return client.get(playlistUrl, playlistHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            response.isSuccessful && response.peekBody(PEEK_BYTES).string().trimStart().startsWith(PLAYLIST_TAG)
        }
    }

    private suspend fun mirrorOrigin(url: String): String? = try {
        client.get(url, headers).use { response ->
            MIRROR_ORIGIN_REGEX.find(response.body.string())?.groupValues?.get(1)?.trimEnd('/')
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    @Serializable
    private class StreamRequest(
        @SerialName("filecode") private val fileCode: String,
        private val device: String,
    )

    @Serializable
    private class StreamResponse(
        @SerialName("streaming_url") val streamingUrl: String? = null,
        val subtitles: List<SubtitleDto>? = null,
    )

    @Serializable
    private class SubtitleDto(
        @SerialName("file_path") private val filePath: String? = null,
        private val language: String? = null,
        private val type: Int? = null,
    ) {
        // Only type 0 entries are subtitle files
        fun toTrack(): Track? {
            if (filePath.isNullOrBlank() || (type != null && type != 0)) return null
            return Track(filePath, language?.ifBlank { null } ?: "Subtitle")
        }
    }

    private companion object {
        val MIRRORS = arrayOf("vidara.to", "vidara.so", "gasobni.com")
        const val PLAYLIST_TAG = "#EXTM3U"
        const val PEEK_BYTES = 64L
        val MIRROR_ORIGIN_REGEX = Regex("""MIRROR_ORIGIN\s*=\s*['"](https?://[^'"]+)""")
    }
}
