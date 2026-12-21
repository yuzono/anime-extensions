package eu.kanade.tachiyomi.animeextension.de.moflixstream

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class ChannelDto(val pagination: PaginationDto<TitleDto>)

@Serializable
class PaginationDto<T>(
    val data: List<T>,
    @SerialName("next_page") val nextPage: Int? = null,
)

@Serializable
class SearchDto(val results: List<TitleDto>)

@Serializable
class TitleDto(
    val id: Long,
    val name: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val description: String? = null,
    @SerialName("is_series") val isSeries: Boolean = false,
    val status: String? = null,
    val year: Int? = null,
    val rating: Double? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val genres: List<GenreDto> = emptyList(),
    @SerialName("primary_video") val primaryVideo: PrimaryVideoDto? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("model_type") val modelType: String = "title",
) {
    val hasVideo get() = primaryVideo != null

    fun toSAnime(baseUrl: String) = SAnime.create().apply {
        url = MoflixStream.titleUrl(id)
        title = name
        thumbnail_url = (poster ?: backdrop)?.takeIf(String::isNotEmpty)?.let {
            if (it.startsWith("http")) it else "$baseUrl/${it.removePrefix("/")}"
        }
        genre = genres.joinToString { it.displayName }.ifEmpty { null }
        status = when (this@TitleDto.status) {
            "ongoing" -> SAnime.ONGOING
            "ended", "released" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@TitleDto.description?.takeIf(String::isNotBlank)?.let { append("$it\n\n") }
            originalTitle?.takeIf { it.isNotBlank() && it != name }?.let { appendLine("Originaltitel: $it") }
            year?.let { appendLine("Jahr: $it") }
            rating?.takeIf { it > 0 }?.let { appendLine("Bewertung: $it/10") }
        }.trim().ifEmpty { null }
    }
}

@Serializable
class PrimaryVideoDto(val id: Long)

@Serializable
class GenreDto(@SerialName("display_name") val displayName: String)

@Serializable
class TitlePageDto(
    val title: TitleDto,
    val seasons: PaginationDto<SeasonDto>? = null,
)

@Serializable
class SeasonPageDto(val pagination: PaginationDto<SeasonDto>)

@Serializable
class SeasonDto(val number: Int)

@Serializable
class EpisodeDto(
    val name: String? = null,
    @SerialName("episode_number") val episodeNumber: Int,
    @SerialName("primary_video") val primaryVideo: PrimaryVideoDto? = null,
    @SerialName("release_date") val releaseDate: String? = null,
)

@Serializable
class EpisodePageDto(val pagination: PaginationDto<EpisodeDto>)

@Serializable
class VideoPageDto(
    val episode: VideoListDto? = null,
    val title: VideoListDto? = null,
)

@Serializable
class VideoListDto(val videos: List<VideoDto> = emptyList())

@Serializable
class VideoDto(
    val src: String? = null,
    val type: String? = null,
    val language: String? = null,
)
