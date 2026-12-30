package aniyomi.lib.googledriveextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class GoogleDriveExtractor(private val client: OkHttpClient, private val headers: Headers) {

    companion object {
        private const val ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
    }

    private val cookieList = client.cookieJar.loadForRequest("https://drive.google.com".toHttpUrl())

    fun videosFromUrl(itemId: String, videoName: String = "Video"): List<Video> {
        val url = "https://drive.usercontent.google.com/download?id=$itemId"
        val docHeaders = headers.newBuilder().apply {
            set("Accept", ACCEPT)
            set("Cookie", cookieList.toStr())
            // With another site's Referer, Google Drive repeats the confirmation page instead of sending the file
            removeAll("Referer")
        }.build()

        return client.newCall(GET(url, docHeaders)).execute().use { response ->
            if (!response.isSuccessful) return emptyList()

            // Small files are sent directly
            if (response.body.contentType()?.subtype != "html") {
                return listOf(Video(videoUrl = url, videoTitle = videoName, headers = docHeaders))
            }

            // Big files need a confirmation. Pages without its form are errors, such as a login or an exceeded quota.
            val document = response.asJsoup()
            val form = document.selectFirst("form#download-form") ?: return emptyList()

            val itemSize = document.selectFirst("span.uc-name-size")
                ?.let { " ${it.ownText()} " }
                ?: ""

            val videoUrl = url.toHttpUrl().newBuilder().apply {
                form.select("input[type=hidden]").forEach {
                    setQueryParameter(it.attr("name"), it.attr("value"))
                }
            }.build().toString()

            listOf(Video(videoUrl = videoUrl, videoTitle = videoName + itemSize, headers = docHeaders))
        }
    }

    private fun List<Cookie>.toStr(): String = this.joinToString("; ") { "${it.name}=${it.value}" }
}
