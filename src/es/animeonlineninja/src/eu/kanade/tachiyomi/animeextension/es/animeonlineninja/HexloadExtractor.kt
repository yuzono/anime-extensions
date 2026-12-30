package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

// The Hexload embed page asks `/download` for the file and plays the direct MP4 it answers with.
class HexloadExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun videosFromUrl(url: String, prefix: String): List<Video> {
        val embedUrl = url.toHttpUrl()
        val fileId = embedUrl.pathSegments.lastOrNull()?.removePrefix("embed-")?.removeSuffix(".html")
            ?.takeIf(String::isNotEmpty) ?: return emptyList()
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val body = FormBody.Builder()
            .add("op", "download3")
            .add("id", fileId)
            .add("ajax", "1")
            .add("method_free", "1")
            .build()
        val requestHeaders = headers.newBuilder()
            .set("Referer", url)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val download = client.post("$origin/download", requestHeaders, body).parseAs<DownloadResponse>()
        val videoUrl = download.result?.url?.takeIf { download.msg == "OK" } ?: return emptyList()
        val videoHeaders = headers.newBuilder().set("Referer", "$origin/").build()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "${prefix}Hexload", headers = videoHeaders))
    }

    @Serializable
    private class DownloadResponse(val msg: String? = null, val result: DownloadResult? = null)

    @Serializable
    private class DownloadResult(val url: String? = null)
}
