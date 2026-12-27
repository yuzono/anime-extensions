package eu.kanade.tachiyomi.animeextension.en.anisnatch

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** Every api call takes some of these; unset ones are left out of the body. */
@Serializable
class ApiRequest(
    val id: Int? = null,
    val ep: Int? = null,
    val page: Int? = null,
    val keyword: String? = null,
    val query: String? = null,
    val token: String? = null,
)

@Serializable
class ConfigDto(
    val key: String,
    val mark: List<Int>,
)

@Serializable
class StatusDto(
    val success: Boolean = true,
    val message: String? = null,
)

@Serializable
class AnimeDto(
    private val id: Int,
    private val title: String,
    @SerialName("title_en") private val titleEn: String? = null,
    private val picture: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id.toString()
        title = titleEn?.ifBlank { null } ?: this@AnimeDto.title
        thumbnail_url = picture
    }
}

@Serializable
class AnimeListDto(
    val anime: List<AnimeDto> = emptyList(),
)

@Serializable
class AnimePageResponse(
    val data: AnimeListDto? = null,
    val totalPages: Int = 1,
)

@Serializable
class AnimeResponse(
    val data: AnimeDataDto,
)

@Serializable
class AnimeDataDto(
    val anime: AnimeDetailsDto,
)

@Serializable
class AnimeDetailsDto(
    val title: String,
    @SerialName("title_en") val titleEn: String? = null,
    val picture: String? = null,
    val status: String? = null,
    val info: InfoDto? = null,
)

@Serializable
class InfoDto(
    val type: String? = null,
    val aired: String? = null,
    val rating: String? = null,
    val score: Double? = null,
    val synopsis: String? = null,
    val duration: String? = null,
    val season: String? = null,
    val source: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
)

@Serializable
class InitResponse(
    val token: String,
)

@Serializable
class EpisodesResponse(
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    val number: Float,
    val title: String? = null,
    val description: String? = null,
    val image: String? = null,
    val airDate: String? = null,
    private val sub: JsonPrimitive? = null,
    private val dub: JsonPrimitive? = null,
    private val filler: JsonPrimitive? = null,
) {
    // The api sends these as booleans or as 0/1
    private val JsonPrimitive?.isSet get() = this != null && (booleanOrNull ?: (intOrNull?.let { it != 0 }) ?: false)

    val hasSub get() = sub.isSet
    val hasDub get() = dub.isSet
    val isFiller get() = filler.isSet
}

@Serializable
class ServersResponse(
    val server: Map<String, List<ServerDto>> = emptyMap(),
)

@Serializable
class ServerDto(
    val title: String,
    val source: String,
)

// =============================== Player ===============================

/** A stream of the site's own player (`const source = {src: …, srcs: […]}`). */
@Serializable
class PlayerSourceDto(
    val url: String? = null,
    val type: String? = null,
    val label: String? = null,
)

@Serializable
class PlayerSubtitleDto(
    val file: String? = null,
    val src: String? = null,
    val label: String? = null,
    val lang: String? = null,
)

@Serializable
class PlayerSkipDto(
    val label: String? = null,
    val start: Double,
    val end: Double,
)
