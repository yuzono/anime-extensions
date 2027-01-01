package aniyomi.lib.gdflixextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import kotlinx.coroutines.CancellationException
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * GDFlix file pages (`/file/<id>`). Each of the page's direct servers becomes one video, titled
 * `<prefix>GDFlix (<server>) [<size>]`; servers behind a login, Telegram or a mirror site are left out.
 */
class GdFlixExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val document = client.get(url, headers).asJsoup()
        val size = document.selectFirst("li:contains(Size)")?.ownText()?.substringAfter(':')?.substringBefore('|')?.trim().orEmpty()
        val suffix = if (size.isNotEmpty()) " [$size]" else ""

        fun video(server: String, videoUrl: String) = Video(videoUrl = videoUrl, videoTitle = "${prefix}GDFlix ($server)$suffix", headers = headers)

        return document.select("a[href]").mapNotNull { element ->
            val link = element.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            val label = element.text().lowercase()
            tryOrNull {
                when {
                    // The page links a downloader page that carries the file's url
                    "cloud download" in label -> link.queryParameter("url")?.let { video("Cloud", it) }
                    "instant dl" in label -> {
                        val location = noRedirectClient.get(link.toString(), headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                            .use { it.header("location") }
                            ?.toHttpUrlOrNull()
                        location?.queryParameter("url")?.let { video("Instant", it) }
                    }
                    "pixeldrain" in link.host -> {
                        val id = link.pathSegments.filter(String::isNotEmpty).lastOrNull()
                        id?.let { video("Pixeldrain", "https://pixeldrain.com/api/file/$it?download") }
                    }
                    else -> null
                }
            }
        }.distinctBy { it.videoUrl }
    }

    private inline fun <T> tryOrNull(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        fun isGdFlixUrl(url: String): Boolean = url.toHttpUrlOrNull()?.host?.contains("gdflix") == true
    }
}
