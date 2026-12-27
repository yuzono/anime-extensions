package aniyomi.lib.vkextractor

import keiyoushi.utils.stringOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
internal class EmbedResponse(
    val response: EmbedResult? = null,
    val error: ApiError? = null,
)

@Serializable
internal class ApiError(
    @SerialName("error_msg") val message: String,
)

@Serializable
internal class EmbedResult(
    val video: EmbedVideo? = null,
)

@Serializable
internal class EmbedVideo(
    private val files: JsonElement? = null,
) {
    /** Quality to url, best first. The other entries of `files` are HLS, DASH and a CDN host. */
    fun mp4Streams(): List<Pair<Int, String>> = (files as? JsonObject).orEmpty()
        .mapNotNull { (key, value) ->
            val quality = key.substringAfter("mp4_", "").toIntOrNull() ?: return@mapNotNull null
            val url = value.stringOrNull?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            quality to url
        }
        .sortedByDescending { it.first }
}
