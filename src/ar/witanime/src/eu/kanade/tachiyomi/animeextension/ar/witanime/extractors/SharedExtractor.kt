package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import okhttp3.Headers
import okhttp3.OkHttpClient

class SharedExtractor(private val client: OkHttpClient) {
    suspend fun videosFromUrl(url: String, headers: Headers, quality: String): List<Video> {
        val document = client.get(url, headers).asJsoup()
        val videoUrl = document.selectFirst("video source, source")?.absUrl("src")
            ?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "4Shared: $quality", headers = headers))
    }
}
