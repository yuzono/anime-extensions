package aniyomi.lib.foursharedextractor

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient

/** Resolves a 4shared file page to the `<source>` URL on its player. */
class FourSharedExtractor(private val client: OkHttpClient) {
    suspend fun videosFromUrl(
        url: String,
        headers: Headers = Headers.EMPTY,
        quality: String = "Mirror",
    ): List<Video> {
        val document = client.get(url, headers, CacheControl.FORCE_NETWORK).useAsJsoup()
        val videoUrl = document.selectFirst("video source, source")?.absUrl("src")
            ?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "4Shared: $quality", headers = headers))
    }
}
