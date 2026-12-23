package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class DotplayExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun videosFromUrl(url: String, title: String): List<Video> {
        val embed = url.toHttpUrl()
        val code = embed.pathSegments.lastOrNull { it.isNotEmpty() } ?: return emptyList()
        val origin = "${embed.scheme}://${embed.host}"
        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", url)
            .build()
        val videoUrl = client.get("$origin/api.php?code=$code", apiHeaders)
            .parseAs<DotplayDto>()
            .videoUrl
            ?.let { encoded ->
                runCatching { Base64.decode(encoded, Base64.DEFAULT).toString(Charsets.UTF_8) }.getOrNull()
            }
            ?.substringBefore('|')
            ?.takeIf { it.startsWith("http") }
            ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = title, headers = apiHeaders))
    }

    @Serializable
    private class DotplayDto(
        @SerialName("video_url") val videoUrl: String? = null,
    )
}
