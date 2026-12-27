package aniyomi.lib.mp4uploadextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.OkHttpClient

class Mp4uploadExtractor(private val client: OkHttpClient) {

    /**
     * Labels the video "[prefix]Mp4Upload[suffix]", or only "[prefix][suffix]" when [prefix] already
     * names the host. The page doesn't tell the resolution.
     */
    fun videosFromUrl(url: String, headers: Headers, prefix: String = "", suffix: String = ""): List<Video> {
        // The bare /<code> page only offers a download, the player is on the embed page
        val code = CODE_REGEX.find(url)?.groupValues?.get(1) ?: return emptyList()

        // The CDN answers 403 to another site's Referer
        val newHeaders = headers.newBuilder()
            .set("Referer", "$BASE_URL/")
            .build()

        val document = client.newCall(GET("$BASE_URL/embed-$code.html", newHeaders)).execute().asJsoup()

        // A removed video's page has no player
        val videoUrl = document.selectFirst("video[src], video source[src]")?.absUrl("src")
            ?.takeIf(String::isNotEmpty)
            ?: return emptyList()

        val name = if (prefix.contains(HOST_NAME, ignoreCase = true)) prefix.trimEnd(' ', '-') else "$prefix$HOST_NAME"

        return listOf(Video(videoUrl = videoUrl, videoTitle = "$name$suffix", headers = newHeaders))
    }

    companion object {
        private const val BASE_URL = "https://www.mp4upload.com"
        private const val HOST_NAME = "Mp4Upload"
        private val CODE_REGEX by lazy { """mp4upload\.com/(?:embed-)?([a-z0-9]{8,})""".toRegex(RegexOption.IGNORE_CASE) }
    }
}
