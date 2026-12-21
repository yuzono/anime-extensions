package eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class FlyFileExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val apiHeaders by lazy {
        headers.newBuilder()
            .set("Origin", ORIGIN)
            .set("Referer", "$ORIGIN/")
            .build()
    }

    suspend fun videosFromUrl(url: String): List<Video> {
        // Links look like https://flyfile.app/v/<id> or /e/<id>.
        var id = url.toHttpUrl().pathSegments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: return emptyList()
        var file = fetchFile(id)
        // The player reloads itself on another file when this one was replaced.
        file.contentRedirect?.let { redirect ->
            id = redirect.trimEnd('/').substringAfterLast('/').takeIf(String::isNotEmpty) ?: return emptyList()
            file = fetchFile(id)
        }

        val hasHls = file.videoAsset?.hasReadyQuality() == true
        if (!hasHls && file.mimeType?.startsWith("video/") != true) return emptyList()

        // Stream tokens are short-lived, so they must not come from the cache.
        val stream = client.get(
            "$API_URL/streaming/assign/$id",
            apiHeaders.newBuilder().set("X-Adblock-Detected", "0").build(),
            CacheControl.FORCE_NETWORK,
        ).parseAs<StreamDto>()

        return if (hasHls) {
            playlistUtils.extractFromHls(
                "${stream.url}/hls/${stream.token}/master.m3u8",
                referer = "$ORIGIN/",
                videoNameGen = { "FlyFile - $it" },
            )
        } else {
            listOf(Video(videoUrl = "${stream.url}/raw/${stream.token}", videoTitle = "FlyFile", headers = apiHeaders))
        }
    }

    private suspend fun fetchFile(id: String): FileDto = client.get("$API_URL/public/file/$id", apiHeaders, CacheControl.FORCE_NETWORK).parseAs()

    @Serializable
    private class FileDto(
        val mimeType: String? = null,
        val contentRedirect: String? = null,
        val videoAsset: VideoAssetDto? = null,
    )

    @Serializable
    private class VideoAssetDto(private val qualities: JsonElement? = null) {
        // Either an array of qualities or the same array encoded as a JSON string.
        fun hasReadyQuality(): Boolean = when (qualities) {
            is JsonArray -> qualities.parseAs<List<QualityDto>>().any { it.status == "READY" }
            is JsonPrimitive -> qualities.contentOrNull?.let { runCatching { it.parseAs<JsonArray>() }.getOrNull() }.orEmpty().isNotEmpty()
            else -> false
        }
    }

    @Serializable
    private class QualityDto(val status: String? = null)

    @Serializable
    private class StreamDto(val url: String, val token: String)

    companion object {
        private const val ORIGIN = "https://flyfile.app"
        private const val API_URL = "https://api.flyfile.app/api"
    }
}
