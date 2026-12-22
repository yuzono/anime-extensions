package eu.kanade.tachiyomi.animeextension.es.jkanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/** The site's own players, which sign their stream urls, and Mediafire. */
class JkanimeExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val baseUrl: String,
) {
    suspend fun nozomiVideos(url: String, title: String): List<Video> {
        val playerHeaders = headers.newBuilder().set("Referer", url).build()
        val dataKey = page(url, playerHeaders).selectFirst("form input[value]")?.attr("value") ?: return emptyList()

        val dataBody = FormBody.Builder().add("data", dataKey).build()
        val postKey = client.post("$baseUrl/gsplay/redirect_post.php", playerHeaders, dataBody)
            .use { it.request.url.fragment } ?: return emptyList()

        val keyBody = FormBody.Builder().add("v", postKey).build()
        val streamUrl = client.post("$baseUrl/gsplay/api.php", playerHeaders, keyBody)
            .parseAs<NozomiResponse>().file ?: return emptyList()
        return video(streamUrl, title)
    }

    suspend fun desuVideos(url: String, title: String): List<Video> = dPlayerVideos(page(url, headers), title)

    suspend fun desukaVideos(url: String, title: String): List<Video> = client.get(url, headers, CacheControl.FORCE_NETWORK).use { response ->
        if (response.header("Content-Type").orEmpty().startsWith("video/")) {
            video(response.request.url.toString(), title)
        } else {
            dPlayerVideos(response.useAsJsoup(), title)
        }
    }

    suspend fun magiVideos(url: String, title: String): List<Video> {
        val streamUrl = page(url, headers).selectFirst("source[src*=.m3u8]")?.absUrl("src") ?: return emptyList()
        return video(streamUrl, title)
    }

    suspend fun mediafireVideos(url: String, title: String): List<Video> {
        val streamUrl = page(url, headers).selectFirst("a#downloadButton[href^=http]")?.attr("href") ?: return emptyList()
        return video(streamUrl, title)
    }

    private suspend fun page(url: String, headers: Headers): Document = client.get(url, headers, CacheControl.FORCE_NETWORK).useAsJsoup()

    private fun dPlayerVideos(document: Document, title: String): List<Video> {
        val script = document.selectFirst("script:containsData(new DPlayer\\({)")?.data() ?: return emptyList()
        val streamUrl = script.substringAfter("url: '", "").substringBefore("'").ifEmpty { return emptyList() }
        return video(streamUrl, title)
    }

    private fun video(streamUrl: String, title: String) = listOf(Video(videoUrl = streamUrl, videoTitle = title, headers = headers, initialized = true))

    @Serializable
    private class NozomiResponse(val file: String? = null)
}
