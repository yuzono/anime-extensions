package eu.kanade.tachiyomi.animeextension.ar.animerco.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.OkHttpClient

class SharedExtractor(private val client: OkHttpClient, private val headers: Headers) {
    fun videoFromUrl(url: String, quality: String = "mirror"): Video? {
        val document = client.newCall(GET(url, headers)).execute().asJsoup()
        val videoUrl = document.selectFirst("source")?.absUrl("src")?.takeIf(String::isNotEmpty) ?: return null
        return Video(videoUrl = videoUrl, videoTitle = "4Shared: $quality")
    }
}
