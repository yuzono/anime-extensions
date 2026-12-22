package aniyomi.lib.vkextractor

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient

class VkExtractor(private val client: OkHttpClient, headers: Headers) {

    // Only the user agent comes from the source: its other headers are meant for its own site
    private val vkHeaders = Headers.Builder()
        .add("Accept", "*/*")
        .add("Origin", VK_URL)
        .add("Referer", "$VK_URL/")
        .apply { headers["User-Agent"]?.let { add("User-Agent", it) } }
        .build()

    /**
     * Resolves a VK embed or video page url the way VK's own embed player does: the embed page
     * holds a guest token, which `video.getEmbed` needs to list the streams.
     *
     * @throws Exception with VK's own message when it refuses the video (private, deleted, ...).
     */
    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val (ownerId, videoId) = extractVideoId(url) ?: return emptyList()
        val hash = HASH_REGEX.find(url)?.groupValues?.get(1)

        val embedUrl = buildString {
            append("$VK_URL/video_ext.php?oid=$ownerId&id=$videoId")
            if (hash != null) append("&hash=$hash")
        }
        val embedResponse = client.get(embedUrl, vkHeaders)
        val token = TOKEN_REGEX.find(embedResponse.bodyString())?.groupValues?.get(1)
            ?: throw Exception("VK: guest token not found")

        // The CDN only serves the kind of browser that asked for the streams. Not every source sets
        // a user agent, so take the one that was actually sent.
        val streamHeaders = vkHeaders.newBuilder()
            .apply { embedResponse.request.header("User-Agent")?.let { set("User-Agent", it) } }
            .build()

        val body = FormBody.Builder()
            .add("owner_id", ownerId)
            .add("video_id", videoId)
            .add("access_token", token)
            .apply { if (hash != null) add("hash", hash) }
            .build()

        val result = client.post(API_URL, streamHeaders, body).parseAs<EmbedResponse>()
        result.error?.let { throw Exception("VK: ${it.message}") }

        return result.response?.video?.mp4Streams().orEmpty().map { (quality, videoUrl) ->
            Video(videoUrl = videoUrl, videoTitle = "$prefix${quality}p", headers = streamHeaders)
        }
    }

    private fun extractVideoId(url: String): Pair<String, String>? = VIDEO_ID_REGEXES
        .firstNotNullOfOrNull { it.find(url) }
        ?.let { it.groupValues[1] to it.groupValues[2] }

    companion object {
        private const val VK_URL = "https://vk.com"
        private const val API_URL = "https://api.vk.com/method/video.getEmbed?v=5.293"

        private val TOKEN_REGEX = Regex(""""access_token":"([^"]+)"""")
        private val HASH_REGEX = Regex("""\bhash=(\w+)""")
        private val VIDEO_ID_REGEXES = listOf(
            Regex("""oid=(-?\d+).*?\bid=(\d+)"""),
            Regex("""(?:video|clip)(-?\d+)_(\d+)"""),
        )
    }
}
