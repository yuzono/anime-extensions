package eu.kanade.tachiyomi.animeextension.en.animostream.extractors

import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
class AbyssDatas(
    val slug: String,
    @SerialName("md5_id") val md5Id: Long,
    @SerialName("user_id") val userId: Long,
    /** An [AbyssMedia] object, or its encrypted form as a string. */
    val media: JsonElement? = null,
    val subtitles: List<AbyssTrack>? = null,
    val config: AbyssConfig? = null,
)

@Serializable
class AbyssConfig(
    val subtitles: List<AbyssTrack>? = null,
)

@Serializable
class AbyssMedia(
    /** Its keys differ between players, so it is read as a raw object. */
    val hls: JsonObject? = null,
    val mp4: AbyssMp4? = null,
    val subtitles: List<AbyssTrack>? = null,
    val tracks: List<AbyssTrack>? = null,
)

@Serializable
class AbyssMp4(
    val sources: List<AbyssMp4Source> = emptyList(),
    val domains: List<String> = emptyList(),
)

@Serializable
class AbyssMp4Source(
    val label: String? = null,
    val size: Long? = null,
    @SerialName("res_id") val resId: Int? = null,
    val sub: String? = null,
    val file: String? = null,
    val url: String? = null,
    val path: String? = null,
)

@Serializable
class AbyssTrack(
    private val src: String? = null,
    private val file: String? = null,
    private val url: String? = null,
    private val label: String? = null,
    private val title: String? = null,
) {
    fun toTrack(): Track? {
        val trackUrl = listOf(src, file, url).firstOrNull { !it.isNullOrEmpty() } ?: return null
        val name = listOf(label, title).firstOrNull { !it.isNullOrEmpty() } ?: "Sub"
        return Track(trackUrl, name)
    }
}
