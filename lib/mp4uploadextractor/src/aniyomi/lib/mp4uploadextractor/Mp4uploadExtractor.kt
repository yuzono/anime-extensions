package aniyomi.lib.mp4uploadextractor

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Extractor for mp4upload.com videos.
 *
 * Since the vjs10 player (2024+) the video URL is embedded directly in the
 * page HTML as a plain `<video src="...">` tag:
 *
 * ```
 * <video src="https://a4.mp4upload.com:183/d/<token>/video.mp4" ...>
 * ```
 *
 * The player lives at `https://www.mp4upload.com/embed-<code>.html`; the
 * URL `https://www.mp4upload.com/<code>` is the download page and does not
 * contain any `<video>` tag. This extractor always builds the
 * `/embed-<code>.html` URL regardless of the input format, and falls back
 * to the legacy `player.src({src: "..."})` pattern in case a mirror still
 * serves the old player.
 *
 * @param client OkHttp client used to fetch the embed page.
 */
class Mp4uploadExtractor(private val client: OkHttpClient) {

    /**
     * Returns the available [Video]s for an mp4upload URL.
     *
     * @param url Any mp4upload URL. Accepted forms:
     *  `/<code>`, `/<code>.html`, `/embed-<code>.html`,
     *  `/embed-<code>-<w>x<h>.html`.
     * @param headers Headers from the calling source. Used both for the
     *  request and for playback, so the CDN accepts the stream. Required
     *  by the repo guidelines (never hardcode User-Agent here).
     * @param prefix Title prefix for the returned [Video], usually the
     *  server name shown in the source (e.g. `"Mp4Upload"`).
     * @return A single-element list with the resolved [Video], or an empty
     *  list if the code could not be extracted or the page could not be
     *  parsed.
     */
    fun videosFromUrl(
        url: String,
        headers: Headers,
        prefix: String = "Mp4Upload",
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
                val videoUrl = extractVideoUrl(body) ?: return emptyList()

                listOf(
                    Video(
                        videoUrl = videoUrl,
                        videoTitle = "$prefix - Mp4Upload",
                        headers = requestHeaders,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractCode(url: String): String? = CODE_REGEX.find(url.trimEnd('/'))?.groupValues?.getOrNull(1)

    private fun extractVideoUrl(body: String): String? {
        VIDEO_TAG_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }

        OLD_PLAYER_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }

        return MP4_URL_REGEX.find(body)?.value
    }

    companion object {
        private const val BASE_URL = "https://www.mp4upload.com"

        private val CODE_REGEX =
            Regex("""/(?:embed-)?([a-z0-9]{8,})(?:-\d+x\d+)?(?:\.html)?(?:[/?].*)?$""")

        private val VIDEO_TAG_REGEX =
            Regex("""<video\b[^>]*?\bsrc\s*=\s*"([^"]+)"""")

        private val OLD_PLAYER_REGEX =
            Regex("""player\.src\(\s*\{\s*src:\s*"([^"]+)""")

        private val MP4_URL_REGEX =
            Regex("""https?://[^"'\s\\]+\.mp4[^"'\s\\]*""")
    }
                  }
