package aniyomi.lib.fireplayerextractor

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * FirePlayer embeds (`/video/<hash>`), such as play.zephyrix.org and ravok.buzz. Their `getVideo`
 * endpoint takes the site that embeds the player as `r`, which some hosts have checked, so pass it as
 * `siteUrl`. The returned master playlist carries every dubbed audio track.
 */
class FireplayerExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    // PlaylistUtils lists any response without variants as a video, error pages included,
    // so the response it parses is checked on its own client
    private val playlistUtils by lazy {
        val playlistClient = client.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val isPlaylist = response.isSuccessful &&
                response.peekBody(PLAYLIST_PEEK_BYTES).string().trimStart().startsWith("#EXTM3U")
            if (!isPlaylist) {
                response.close()
                throw IOException("Not an HLS playlist (HTTP ${response.code}): ${chain.request().url}")
            }
            response
        }.build()
        PlaylistUtils(playlistClient, headers)
    }

    suspend fun videosFromUrl(url: String, siteUrl: String, prefix: String = ""): List<Video> {
        val httpUrl = url.toHttpUrl()
        val origin = "${httpUrl.scheme}://${httpUrl.host}"
        val hash = httpUrl.pathSegments.last { it.isNotEmpty() }

        val requestHeaders = headers.newBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Origin", origin)
            .set("Referer", url)
            .build()
        val body = FormBody.Builder()
            .add("hash", hash)
            .add("r", siteUrl)
            .build()
        val data = client.post("$origin/player/index.php?data=$hash&do=getVideo", requestHeaders, body)
            .parseAs<VideoDto>()

        // videoSource (master.txt) lists the audio renditions, securedLink may not; it is the fallback
        val playlistUrls = listOfNotNull(data.videoSource, data.securedLink)
            .filter(String::isNotBlank)
            .mapNotNull { httpUrl.resolve(it)?.toString() }
            .distinct()

        val streamHeaders = headers.newBuilder().set("Referer", "$origin/").build()
        var error: Exception? = null
        for (playlistUrl in playlistUrls) {
            try {
                val videos = withContext(Dispatchers.IO) {
                    playlistUtils.extractFromHls(
                        playlistUrl = playlistUrl,
                        referer = "$origin/",
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        videoNameGen = { quality -> "$prefix$quality" },
                    )
                }
                // A master whose variants are all audio-only yields nothing: try the next link
                if (videos.isNotEmpty()) return videos
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = error ?: e
            }
        }
        error?.let { throw it }
        return emptyList()
    }

    @Serializable
    private class VideoDto(
        val videoSource: String? = null,
        val securedLink: String? = null,
    )

    companion object {
        private const val PLAYLIST_PEEK_BYTES = 1024L
        private val HASH_REGEX = Regex("""^/video/[a-f0-9]{32}/?$""")

        fun isFireplayerUrl(url: String): Boolean = url.toHttpUrlOrNull()?.encodedPath?.let(HASH_REGEX::matches) == true
    }
}
