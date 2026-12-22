package eu.kanade.tachiyomi.animeextension.es.jkanime

import eu.kanade.tachiyomi.animesource.model.SAnime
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
class AnimeDto(
    private val title: String,
    val url: String,
    private val synopsis: String? = null,
    private val image: String? = null,
    private val studios: String? = null,
    private val estado: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        title = this@AnimeDto.title
        description = synopsis
        thumbnail_url = image
        author = studios
        status = parseStatus(estado)
    }
}

@Serializable
class AnimePageDto(
    val data: List<AnimeDto>,
    @SerialName("next_page_url") val nextPageUrl: String? = null,
)

internal fun parseStatus(status: String?): Int = when (status?.trim()) {
    "Por estrenar", "En emision" -> SAnime.ONGOING
    "Concluido" -> SAnime.COMPLETED
    else -> SAnime.UNKNOWN
}
