package eu.kanade.tachiyomi.animeextension.hi.animeplay

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
class HomeResponse(val data: HomeDto)

@Serializable
class HomeDto(
    val topRated: List<ItemDto> = emptyList(),
    val newSeries: List<ItemDto> = emptyList(),
    val newMovies: List<ItemDto> = emptyList(),
)

@Serializable
class SearchResponse(val results: List<ItemDto> = emptyList())

@Serializable
class ItemDto(
    private val id: String,
    private val title: String,
    private val poster: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id
        title = this@ItemDto.title
        thumbnail_url = poster
    }
}

@Serializable
class InfoDto(
    val title: String,
    val type: String? = null,
    val hindiTitle: String? = null,
    val poster: String? = null,
    // A number, or "N/A"
    private val rating: JsonPrimitive? = null,
    val releaseYear: String? = null,
    val audio: String? = null,
    val seasonsList: List<Int> = emptyList(),
    val episodesList: List<EpisodeDto> = emptyList(),
) {
    val isMovie get() = type == "movie"

    fun toSAnime() = SAnime.create().apply {
        title = this@InfoDto.title
        thumbnail_url = poster
        description = buildString {
            hindiTitle?.takeIf(String::isNotBlank)?.let { append("Also known as: $it\n") }
            audio?.takeIf(String::isNotBlank)?.let { append("Audio: $it\n") }
            releaseYear?.let { append("Year: $it\n") }
            rating?.contentOrNull?.toDoubleOrNull()?.let { append("Rating: $it\n") }
        }.trim().ifEmpty { null }
        initialized = true
    }
}

@Serializable
class SeasonResponse(val episodes: List<EpisodeDto> = emptyList())

@Serializable
class EpisodeDto(
    private val id: String,
    private val title: String? = null,
    private val episodeNumber: Int? = null,
    val season: String? = null,
) {
    fun toSEpisode(isMovie: Boolean) = SEpisode.create().apply {
        url = id
        name = when {
            isMovie -> "Movie"
            else -> "S${season ?: 1} E${episodeNumber ?: 0}" + (title?.takeIf(String::isNotBlank)?.let { " - $it" } ?: "")
        }
        episode_number = (episodeNumber ?: 1).toFloat()
    }
}

@Serializable
class EmbedResponse(val servers: List<ServerDto> = emptyList())

@Serializable
class ServerDto(
    val name: String,
    val url: String,
    val quality: String? = null,
)
