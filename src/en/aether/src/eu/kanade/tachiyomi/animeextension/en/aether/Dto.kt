package eu.kanade.tachiyomi.animeextension.en.aether

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TmdbPageDto(
    val page: Int = 1,
    val results: List<TmdbMediaDto> = emptyList(),
    @SerialName("total_pages")
    val totalPages: Int = 1,
)

@Serializable
data class TmdbMediaDto(
    val id: Int,
    @SerialName("media_type")
    val mediaType: String? = null,
    val title: String? = null,
    val name: String? = null,
    @SerialName("poster_path")
    val posterPath: String? = null,
    @SerialName("backdrop_path")
    val backdropPath: String? = null,
    @SerialName("release_date")
    val releaseDate: String? = null,
    @SerialName("first_air_date")
    val firstAirDate: String? = null,
)

@Serializable
data class TmdbDetailsDto(
    val id: Int,
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    val status: String? = null,
    @SerialName("poster_path")
    val posterPath: String? = null,
    @SerialName("backdrop_path")
    val backdropPath: String? = null,
    @SerialName("release_date")
    val releaseDate: String? = null,
    @SerialName("first_air_date")
    val firstAirDate: String? = null,
    val genres: List<TmdbGenreDto> = emptyList(),
    val seasons: List<TmdbSeasonDto> = emptyList(),
    val credits: TmdbCreditsDto? = null,
    val runtime: Int? = null,
)

@Serializable
data class TmdbGenreDto(
    val id: Int,
    val name: String,
)

@Serializable
data class TmdbSeasonDto(
    val id: Int = 0,
    val name: String? = null,
    @SerialName("season_number")
    val seasonNumber: Int,
    @SerialName("episode_count")
    val episodeCount: Int = 0,
)

@Serializable
data class TmdbSeasonDetailDto(
    @SerialName("season_number")
    val seasonNumber: Int,
    val episodes: List<TmdbEpisodeDto> = emptyList(),
)

@Serializable
data class TmdbEpisodeDto(
    val name: String? = null,
    @SerialName("episode_number")
    val episodeNumber: Int,
    @SerialName("season_number")
    val seasonNumber: Int,
    @SerialName("air_date")
    val airDate: String? = null,
    @SerialName("still_path")
    val stillPath: String? = null,
    val overview: String? = null,
)

@Serializable
data class TmdbCreditsDto(
    val cast: List<TmdbCastDto> = emptyList(),
)

@Serializable
data class TmdbCastDto(
    val name: String,
)

@Serializable
data class VdrkSubtitleDto(
    val label: String,
    val file: String,
)

@Serializable
data class FemboxResponseDto(
    val sources: List<FemboxSourceDto> = emptyList(),
    val subtitles: List<FemboxSubtitleDto> = emptyList(),
)

@Serializable
data class FemboxSourceDto(
    val url: String? = null,
    val file: String? = null,
    val quality: String? = null,
    val label: String? = null,
    val type: String? = null,
)

@Serializable
data class FemboxSubtitleDto(
    val url: String? = null,
    val file: String? = null,
    val label: String? = null,
    val language: String? = null,
)

@Serializable
data class AetherHosterData(
    val kind: String,
    val url: String,
    val mediaPath: String,
)
