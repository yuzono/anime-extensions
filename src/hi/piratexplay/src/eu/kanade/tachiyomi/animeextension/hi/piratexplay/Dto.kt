package eu.kanade.tachiyomi.animeextension.hi.piratexplay

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.Serializable

@Serializable
class SeasonResponse(val data: SeasonDto)

@Serializable
class SeasonDto(
    val tmdb: TmdbDto? = null,
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class TmdbDto(
    val poster: String? = null,
    val genre: List<String>? = null,
    private val status: String? = null,
) {
    fun parseStatus(): Int = when (status?.lowercase()) {
        "returning series", "in production" -> SAnime.ONGOING
        "ended", "canceled" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }
}

@Serializable
class EpisodeDto(
    val season: Int,
    val episode: Int,
)
