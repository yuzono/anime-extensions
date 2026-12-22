package eu.kanade.tachiyomi.animeextension.es.jkanime

import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat

/** An external server of the episode page, with its url in base64. */
@Serializable
class JsLinks(
    val remote: String? = null,
    val server: String? = null,
    val lang: Int? = null,
)

@Serializable
class EpisodeDto(
    val number: Float,
    private val timestamp: String? = null, // 2011-07-06 10:31:24
) {
    fun toSEpisode(animePath: String, dateFormat: SimpleDateFormat) = SEpisode.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "$animePath/$numberText"
        name = "Episodio $numberText"
        episode_number = number
        date_upload = dateFormat.tryParse(timestamp)
    }
}

@Serializable
class EpisodesPageDto(
    val data: List<EpisodeDto>,
    @SerialName("last_page") val lastPage: Int,
    val total: Int,
)

@Serializable
data class AnimeDto(
    val title: String,
    val synopsis: String?,
    @SerialName("image")
    val thumbnailUrl: String,
    val studios: String?,
    @SerialName("estado")
    val status: String?,
    @SerialName("status")
    val statusEn: String?,
    val url: String,
    @SerialName("slug")
    val slug: String?,
    @SerialName("tipo")
    val type: String?, // ONA, Serie
    @SerialName("type")
    val typeEn: String?, // ONA, TV
    @SerialName("base64_id")
    val base64Id: String?,
    @SerialName("short_title")
    val shortTitle: String?,
)

@Serializable
data class AnimePageDto(
    @SerialName("current_page")
    val currentPage: Int?,
    @SerialName("last_page")
    val lastPage: Int?,
    @SerialName("next_page_url")
    val nextPageUrl: String?,
    val data: List<AnimeDto>,
)
