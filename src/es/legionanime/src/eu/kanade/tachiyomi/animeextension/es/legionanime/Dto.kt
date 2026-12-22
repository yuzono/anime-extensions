package eu.kanade.tachiyomi.animeextension.es.legionanime

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat

// "response" is only a message when "success" is 0
@Serializable
class ApiResponse(
    val success: Int,
    val response: JsonElement,
)

@Serializable
class AnimeDto(
    private val id: Int,
    @SerialName("nombre") private val name: String,
    @SerialName("img_url") private val imgUrl: String? = null,
    @SerialName("img_extra") private val malImage: String? = null,
) {
    fun toSAnime(baseUrl: String) = SAnime.create().apply {
        url = "$baseUrl/v1/episodes/$id"
        title = name
        // Entries without their own cover only have the folder, "featureds/"
        thumbnail_url = when {
            !imgUrl.isNullOrEmpty() && !imgUrl.endsWith("/") -> IMAGE_URL + imgUrl
            !malImage.isNullOrEmpty() -> MAL_IMAGE_URL + malImage
            else -> null
        }
    }

    companion object {
        private const val IMAGE_URL = "https://la-space-4.sfo2.cdn.digitaloceanspaces.com/"
        private const val MAL_IMAGE_URL = "https://cdn.myanimelist.net/images/anime/"
    }
}

@Serializable
class AnimePageDto(
    val anime: DetailsDto,
    val episodes: List<EpisodeDto>,
)

@Serializable
class DetailsDto(
    private val name: String,
    @SerialName("alternative_name") private val alternativeName: String? = null,
    @SerialName("japanese_name") private val japaneseName: String? = null,
    private val synopsis: String? = null,
    private val genres: String? = null,
    private val status: String? = null,
    // One id as a number, or several as "43,523"
    private val studios: JsonPrimitive? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        title = name
        description = buildString {
            append(synopsis.orEmpty().trim())
            val otherNames = listOfNotNull(alternativeName, japaneseName).filter(String::isNotBlank)
            if (otherNames.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Otros nombres: ", otherNames.joinToString(" / "))
            }
        }.ifEmpty { null }
        genre = genres?.ifBlank { null }
        val studioIds = studios?.content.orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }
        author = STUDIOS.filterValues { it in studioIds }.keys.joinToString().ifEmpty { null }
        status = when (this@DetailsDto.status) {
            "En emisión" -> SAnime.ONGOING
            "Finalizado" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }
}

@Serializable
class EpisodeDto(
    private val id: Int,
    private val name: String,
    @SerialName("release_date") private val releaseDate: String? = null,
) {
    fun toSEpisode(baseUrl: String, dateFormat: SimpleDateFormat) = SEpisode.create().apply {
        url = "$baseUrl/v2/episode_links/$id"
        name = "Episodio ${this@EpisodeDto.name}"
        // Double episodes are named like "269 (268 y 269)"
        this@EpisodeDto.name.substringBefore(" ").toFloatOrNull()?.let { episode_number = it }
        date_upload = dateFormat.tryParse(releaseDate)
    }
}

@Serializable
class EpisodeLinksDto(
    val players: List<PlayerDto>,
)

@Serializable
class PlayerDto(
    @SerialName("option") val server: String,
    @SerialName("name") private val link: String,
) {
    // Links are "F-<url>", or "<prefix>-<url>" with the url reversed
    val url: String
        get() = when {
            link.startsWith("http") -> link
            link.startsWith("F-") -> link.substringAfter("-")
            else -> link.substringAfter("-").reversed()
        }
}
