package aniyomi.lib.hubcloudextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import kotlinx.coroutines.CancellationException
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/**
 * HubCloud file pages (`/drive/<id>` on a hubcloud host, or the `hubcloud.php` page they link to). Each of
 * the page's servers becomes one video, titled `<prefix>HubCloud (<server>) [<size>]`.
 */
class HubCloudExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val href = if (url.contains("hubcloud.php")) {
            url
        } else {
            val raw = client.get(url, headers).asJsoup().selectFirst("#download")?.attr("href")
                ?.takeIf(String::isNotEmpty)
                ?: return emptyList()
            if (raw.startsWith("http", ignoreCase = true)) {
                raw
            } else {
                url.toHttpUrl().resolve("/" + raw.trimStart('/'))?.toString() ?: return emptyList()
            }
        }

        val document = client.get(href, headers).asJsoup()
        val size = document.selectFirst("i#size")?.text().orEmpty()
        val suffix = if (size.isNotEmpty()) " [$size]" else ""

        return document.select("a.btn, a[class*=btn]").mapNotNull { element ->
            val link = element.absUrl("href").takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val label = element.ownText().lowercase()
            tryOrNull { serverVideo(document, link, label, href, prefix, suffix) }
        }
    }

    private suspend fun serverVideo(document: Document, link: String, label: String, referer: String, prefix: String, suffix: String): Video? {
        fun video(server: String, videoUrl: String) = Video(videoUrl = videoUrl, videoTitle = "${prefix}HubCloud ($server)$suffix", headers = headers)

        suspend fun directLink() = if (link.contains("r2.cloudflarestorage.com")) link else redirectUrl(link, referer)

        return when {
            label.contains("fslv2") -> video("FSL Server v2", directLink())
            label.contains("fsl server") -> video("FSL Server", directLink())
            label.contains("download file") -> video("Download", redirectUrl(link, referer))
            label.contains("buzzserver") || label.contains("buzz server") -> {
                val buzzHeaders = headers.newBuilder().set("Referer", link).build()
                val location = noRedirectClient.get("${link.trimEnd('/')}/download", buzzHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                    .use { it.header("hx-redirect") }
                location?.takeIf(String::isNotBlank)?.let { video("BuzzServer", it) }
            }
            label.contains("pixeldra") || label.contains("pixelserver") || label.contains("pixel server") || "pixeldrain" in link -> {
                val realLink = PIXELDRAIN_VAR_REGEX.find(document.html())?.groupValues?.get(1) ?: link
                pixeldrainUrl(realLink)?.let { video("Pixeldrain", it) }
            }
            label.contains("s3 server") -> video("S3 Server", directLink())
            label.contains("mega server") -> video("Mega Server", directLink())
            label.contains("pdl server") -> video("PDL Server", directLink())
            label.contains("10gbps") || label.contains("10 gbps") || label.contains("10gb") -> {
                val finalUrl = client.get(link, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                    .use { it.request.url }
                // The download can land on a dl.php wrapper page that carries the media url in its link parameter
                val mediaUrl = if (finalUrl.encodedPath.endsWith("/dl.php")) {
                    finalUrl.queryParameter("link")?.toHttpUrlOrNull()
                } else {
                    finalUrl.takeIf { it.host == "googleusercontent.com" || it.host.endsWith(".googleusercontent.com") }
                }
                mediaUrl?.let { video("10Gbps", it.toString()) }
            }
            // Unlabelled workers.dev buttons serve the file itself
            link.toHttpUrlOrNull()?.host?.endsWith(".workers.dev") == true -> video("Direct", link)
            else -> null
        }
    }

    private suspend fun redirectUrl(url: String, referer: String): String {
        val redirectHeaders = headers.newBuilder().set("Referer", referer).build()
        return tryOrNull {
            client.get(url, redirectHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                .use { it.request.url.toString() }
        } ?: url
    }

    private fun pixeldrainUrl(url: String): String? {
        val httpUrl = url.toHttpUrlOrNull()
        val fileId = if (httpUrl == null) {
            url.trim().takeIf { it.isNotEmpty() && '/' !in it }
        } else {
            val segments = httpUrl.pathSegments.filter(String::isNotEmpty)
            val marker = segments.indexOfFirst { it == "u" || it == "file" }
            if (marker >= 0) segments.getOrNull(marker + 1) else segments.lastOrNull()
        } ?: return null
        return "https://pixeldrain.com/api/file/$fileId?download"
    }

    private inline fun <T> tryOrNull(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private val PIXELDRAIN_VAR_REGEX = Regex("""var\s+pxl\s*=\s*"([^"]+)"""")

        fun isHubCloudUrl(url: String): Boolean {
            val httpUrl = url.toHttpUrlOrNull() ?: return false
            return "hubcloud" in httpUrl.host || httpUrl.encodedPath.contains("hubcloud.php")
        }
    }
}
