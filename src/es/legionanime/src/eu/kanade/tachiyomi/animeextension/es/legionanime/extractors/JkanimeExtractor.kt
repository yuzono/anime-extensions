package eu.kanade.tachiyomi.animeextension.es.legionanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.useAsJsoup
import okhttp3.OkHttpClient

class JkanimeExtractor(
    private val client: OkHttpClient,
) {

    suspend fun getDesuFromUrl(url: String, prefix: String = ""): Video? {
        val document = client.newCall(GET(url)).awaitSuccess().useAsJsoup()
        val script = document.selectFirst("script:containsData(var parts = {)")!!.data()
        val streamUrl = script.substringAfter("url: '").substringBefore("'")
        if (streamUrl.isNotBlank()) {
            return Video(videoUrl = streamUrl, videoTitle = "${prefix}Desu")
        }
        return null
    }

    suspend fun amazonExtractor(url: String): String {
        val document = client.newCall(GET(url.replace(".com", ".tv"))).awaitSuccess().useAsJsoup()
        val videoURl = document.selectFirst("script:containsData(sources: [)")!!.data()
            .substringAfter("[{\"file\":\"")
            .substringBefore("\",").replace("\\", "")
        return try {
            if (client.newCall(GET(videoURl)).awaitSuccess().use { it.code } == 200) videoURl else ""
        } catch (_: Exception) {
            ""
        }
    }
}
