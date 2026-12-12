package eu.kanade.tachiyomi.animeextension.ar.animelek.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.OkHttpClient

class SharedExtractor(private val client: OkHttpClient) {
    fun videoFromUrl(url: String, quality: String): Video? {
        val document = client.newCall(GET(url)).execute().asJsoup()
        if (document.select("div.error4shared").text().contains("This file is not available any more")) return null
        val videoUrl = document.selectFirst("source")?.absUrl("src")?.takeIf { it.isNotEmpty() } ?: return null
        return Video(videoUrl = videoUrl, videoTitle = quality)
    }
}
