package eu.kanade.tachiyomi.animeextension.es.hentaijk

import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale

@Serializable
class EpisodesPageDto(
    val data: List<EpisodeDto>,
    @SerialName("current_page") val currentPage: Int,
    @SerialName("last_page") val lastPage: Int,
)

@Serializable
class EpisodeDto(
    private val number: Float,
    private val timestamp: String? = null,
) {
    fun toSEpisode(animeUrl: String) = SEpisode.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "${animeUrl.trimEnd('/')}/$numberText/"
        name = "Episodio $numberText"
        episode_number = number
        date_upload = DATE_FORMAT.tryParse(timestamp)
    }
}

/** An external host of `var servers` in the episode page, with its url in base64. */
@Serializable
class ServerDto(
    val remote: String,
    val server: String,
    val lang: Int? = null,
)

private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
