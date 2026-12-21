package eu.kanade.tachiyomi.multisrc.torofilm

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * FirePlayer embeds (`/video/<hash>`), such as play.zephyrix.org and ravok.buzz. Their `getVideo`
 * endpoint answers 404 unless `r` is the page that embeds the player, which `lib:fireplayerextractor`
 * leaves empty. The returned master playlist carries every dubbed audio track.
 */
class FirePlayerExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, siteUrl: String, prefix: String): List<Video> {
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

        // videoSource (master.txt) lists the audio renditions, securedLink may not
        val playlistUrl = (data.videoSource ?: data.securedLink)
            ?.let { httpUrl.resolve(it)?.toString() }
            ?: return emptyList()

        val streamHeaders = headers.newBuilder().set("Referer", "$origin/").build()
        return playlistUtils.extractFromHls(
            playlistUrl = playlistUrl,
            referer = "$origin/",
            masterHeaders = streamHeaders,
            videoHeaders = streamHeaders,
            videoNameGen = { quality -> "$prefix$quality" },
        )
    }

    @Serializable
    private class VideoDto(
        val videoSource: String? = null,
        val securedLink: String? = null,
    )

    companion object {
        private val HASH_REGEX = Regex("""^/video/[a-f0-9]{32}/?$""")

        fun isFirePlayerUrl(url: String): Boolean = url.toHttpUrlOrNull()?.encodedPath?.let(HASH_REGEX::matches) == true
    }
}
