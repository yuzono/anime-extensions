package aniyomi.lib.mediafireextractor

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/** Resolves a MediaFire file page to the direct `download*.mediafire.com` URL. */
class MediaFireExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    suspend fun videosFromUrl(url: String, title: String = "MediaFire"): List<Video> {
        val fileUrl = fileUrl(url) ?: return emptyList()
        // Always over HTTPS, also when the page has an old http:// link
        return listOf(Video(videoUrl = "https://" + fileUrl.substringAfter("://"), videoTitle = title, headers = headers))
    }

    private suspend fun fileUrl(url: String): String? {
        val document = page(url)
        document.directUrl()?.let { return it }
        // The button may lead to a second MediaFire page that has the file.
        val next = document.selectFirst("a#downloadButton")?.absUrl("href")?.toHttpUrlOrNull()
            // Not another file server, whose answer would be the whole file
            ?.takeIf { it.host == "mediafire.com" || (it.host.endsWith(".mediafire.com") && !it.host.startsWith("download")) }
            ?: return null
        return page(next.toString()).directUrl()
    }

    private suspend fun page(url: String): Document = client.get(url, headers, CacheControl.FORCE_NETWORK).useAsJsoup()

    private fun Document.directUrl(): String? = selectFirst("a#downloadButton")?.absUrl("href")
        ?.takeIf { it.toHttpUrlOrNull()?.host?.let(FILE_HOST_REGEX::matches) == true }
        ?: FILE_REGEX.find(html())?.value

    companion object {
        private val FILE_HOST_REGEX = Regex("""download\d*\.mediafire\.com""")
        private val FILE_REGEX = Regex("""https?://download\d*\.mediafire\.com/[^'"\s<>]+""")
    }
}
