package eu.kanade.tachiyomi.animeextension.es.jkanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/** The site's own players, which sign their stream urls. */
class JkanimeExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val baseUrl: String,
) {
    suspend fun nozomiVideos(url: String, title: String): List<Video> {
        val playerHeaders = headers.newBuilder().set("Referer", url).build()
        val dataKey = page(url, playerHeaders).selectFirst("form input[value]")?.attr("value") ?: return emptyList()

        val dataBody = FormBody.Builder().add("data", dataKey).build()
        val postKey = client.post("$baseUrl/gsplay/redirect_post.php", playerHeaders, dataBody)
            .use { it.request.url.fragment } ?: return emptyList()

        val keyBody = FormBody.Builder().add("v", postKey).build()
        val streamUrl = client.post("$baseUrl/gsplay/api.php", playerHeaders, keyBody)
            .parseAs<NozomiResponse>().file ?: return emptyList()
        return video(streamUrl, title)
    }

    /** The Desu, Magi, Tengu and Desuka players. Tengu's page has no url when the episode isn't there. */
    suspend fun playerVideos(url: String, title: String): List<Video> {
        val response = client.get(url, headers, CacheControl.FORCE_NETWORK)
        // Desuka may redirect straight to the file
        if (response.header("Content-Type").orEmpty().startsWith("video/")) {
            return response.use { video(it.request.url.toString(), title) }
        }
        val page = response.bodyString()
        val streamUrl = (STREAM_REGEX.find(page) ?: D_PLAYER_REGEX.find(page))?.groupValues?.get(1) ?: return emptyList()
        // Magi has it in an html attribute
        return video(streamUrl.replace("&amp;", "&"), title)
    }

    private suspend fun page(url: String, headers: Headers): Document = client.get(url, headers, CacheControl.FORCE_NETWORK).useAsJsoup()

    private fun video(streamUrl: String, title: String) = listOf(
        Video(
            videoUrl = streamUrl,
            videoTitle = title,
            headers = headers,
            initialized = true,
            mpvArgs = listOf(
                "demuxer-lavf-o" to "force_mpegts=1",
            ),
            ffmpegStreamArgs = listOf(
                "force_mpegts" to "1",
            ),
        ),
    )

    @Serializable
    private class NozomiResponse(val file: String? = null)

    companion object {
        private val STREAM_REGEX = Regex("""['"](https?://[^'"\s]+\.(?:m3u8|mp4)(?:\?[^'"\s]*)?)['"]""")
        private val D_PLAYER_REGEX = Regex("""url:\s*'(https?://[^']+)'""")
    }
}
