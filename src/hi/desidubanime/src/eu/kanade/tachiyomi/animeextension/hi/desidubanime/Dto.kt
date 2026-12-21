package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

// A failed request answers `data` with a message instead of an object
@Serializable
class SearchResponse(
    val success: Boolean = false,
    val data: JsonElement? = null,
)

@Serializable
class SearchData(
    val html: String = "",
    @SerialName("max_pages") val maxPages: Int = 0,
    @SerialName("current_page") val currentPage: Int = 1,
)

@Serializable
class EpisodesResponse(
    val data: EpisodesData? = null,
)

@Serializable
class EpisodesData(
    val episodes: List<EpisodeDto> = emptyList(),
    @SerialName("max_episodes_page") val maxPages: Int = 1,
)

@Serializable
class EpisodeDto(
    private val url: String,
    private val number: String? = null,
    private val title: String? = null,
    private val released: String? = null,
    @SerialName("meta_number") private val metaNumber: String? = null,
) {
    fun toSEpisode() = SEpisode.create().apply {
        url = this@EpisodeDto.url.toHttpUrlOrNull()?.encodedPath ?: this@EpisodeDto.url
        val label = number?.ifBlank { null }
        name = listOfNotNull(label, title?.ifBlank { null }?.takeIf { it != label })
            .joinToString(" - ")
            .ifEmpty { "Episode" }
        episode_number = metaNumber?.toFloatOrNull()
            ?: label?.let { NUMBER_REGEX.find(it)?.value?.toFloatOrNull() }
            ?: -1F
        // "2025-07-18" or "2025-07-18 00:00:00"
        date_upload = DATE_FORMAT.tryParse(released?.take(10))
    }

    companion object {
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
    }
}

// The "Mirror" player lists the same video on several hosts
@Serializable
class MirrorResponse(
    val sources: Map<String, MirrorSource> = emptyMap(),
    // Either an object of host key to file id, or that object as base64 JSON
    val mresult: JsonElement? = null,
)

@Serializable
class MirrorSource(
    val siteUrl: String? = null,
    @SerialName("embed_suffix") val embedSuffix: String? = null,
    val friendlyName: String? = null,
)
