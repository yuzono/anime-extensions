package aniyomi.lib.mp4uploadextractor

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * Extractor for mp4upload.com videos.
 *
 * Since the vjs10 player (2024+) the video URL is embedded directly in the
 * page HTML as a plain `<video src="...">` tag. This extractor uses Jsoup
 * to safely parse the HTML, resolve relative URLs, and decode HTML entities.
 *
 * @param client OkHttp client used to fetch the embed page.
 */
class Mp4uploadExtractor(private val client: OkHttpClient) {

    /**
     * Returns the available [Video]s for an mp4upload URL.
     *
     * @param url Any mp4upload URL.
     * @param headers Headers from the calling source.
     * @param prefix Title prefix for the returned [Video].
     * @param suffix Title suffix (kept for backward compatibility with existing callers like Kuronime).
     */
    fun videosFromUrl(
        url: String,
        headers: Headers,
        prefix: String = "Mp4Upload",
        suffix: String = "",
    ): List<Video> {
        val code = extractCode(url) ?: return emptyList()
        val embedUrl = "$BASE_URL/embed-$code.html"

        val requestHeaders = headers.newBuilder()
            .set("Referer", "$BASE_URL/")
            .build()

        val request = Request.Builder()
            .url(embedUrl)
            .headers(requestHeaders)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()

                val document = Jsoup.parse(body, embedUrl)
                val videoUrl = extractVideoUrl(body, document) ?: return emptyList()

                val resolution = document.selectFirst("video")?.attr("height")?.toIntOrNull()

                val videoTitle = buildString {
                    append(prefix)
                    if (prefix != "Mp4Upload") append(" - Mp4Upload")
                    if (suffix.isNotBlank()) {
                        if (prefix == "Mp4Upload") {
                            append(" - ")
                        } else {
                            append(" ")
                        }
                        append(suffix)
                    }
                }

                listOf(
                    Video(
                        videoUrl = videoUrl,
                        videoTitle = videoTitle,
                        headers = requestHeaders,
                        resolution = resolution,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractCode(url: String): String? = CODE_REGEX.find(url.trimEnd('/'))?.groupValues?.getOrNull(1)

    private fun extractVideoUrl(body: String, document: org.jsoup.nodes.Document): String? {
        document.selectFirst("video[src]")?.let { videoTag ->
            val src = videoTag.absUrl("src")
            if (src.isNotBlank() && src.startsWith("http")) return src
        }

        OLD_PLAYER_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }

        return MP4_URL_REGEX.find(body)?.value
    }

    companion object {
        private const val BASE_URL = "https://www.mp4upload.com"

        private val CODE_REGEX =
            Regex("""/(?:embed-)?([a-z0-9]{8,})(?:-\d+x\d+)?(?:\.html)?(?:[/?].*)?$""")

        private val OLD_PLAYER_REGEX =
            Regex("""player\.src\(\s*\{\s*src:\s*"([^"]+)""")

        private val MP4_URL_REGEX =
            Regex("""https?://[^"'\s\\]+\.mp4[^"'\s\\]*""")
    }
}
