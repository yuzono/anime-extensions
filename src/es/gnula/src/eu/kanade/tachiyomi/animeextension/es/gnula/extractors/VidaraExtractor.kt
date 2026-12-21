package eu.kanade.tachiyomi.animeextension.es.gnula.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class VidaraExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, prefix: String = "Vidara - "): List<Video> {
        val httpUrl = url.toHttpUrl()
        val fileCode = httpUrl.pathSegments.getOrNull(1) ?: return emptyList()
        val origin = "${httpUrl.scheme}://${httpUrl.host}"

        val requestHeaders = headers.newBuilder()
            .set("Referer", url)
            .set("Origin", origin)
            .build()

        val stream = client.post("$origin/api/stream", requestHeaders, StreamRequest(fileCode, "web").toJsonRequestBody())
            .parseAs<StreamResponse>()

        return playlistUtils.extractFromHls(
            stream.streamingUrl ?: return emptyList(),
            referer = "$origin/",
            subtitleList = stream.subtitles.orEmpty().mapNotNull { it.toTrack() },
            videoNameGen = { "$prefix$it" },
        )
    }

    @Serializable
    private class StreamRequest(
        @SerialName("filecode") private val fileCode: String,
        private val device: String,
    )

    @Serializable
    private class StreamResponse(
        @SerialName("streaming_url") val streamingUrl: String? = null,
        val subtitles: List<Subtitle>? = null,
    )

    @Serializable
    private class Subtitle(
        @SerialName("file_path") private val filePath: String? = null,
        private val language: String? = null,
    ) {
        fun toTrack(): Track? {
            if (filePath.isNullOrBlank() || language.isNullOrBlank()) return null
            return Track(filePath, language)
        }
    }
}
