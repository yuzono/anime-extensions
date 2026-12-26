package eu.kanade.tachiyomi.animeextension.all.fourkhdhub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class HosterData(
    val suffix: String,
    val links: List<String>,
)

@Serializable
class RedirectData(
    val o: String? = null,
    val data: String? = null,
    @SerialName("blog_url") val blogUrl: String? = null,
)

@Serializable
class TmdbSearchResponse(
    val results: List<TmdbSearchResult> = emptyList(),
)

@Serializable
class TmdbSearchResult(
    val id: Int,
    @SerialName("media_type") val mediaType: String? = null,
    val name: String? = null,
    val title: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
)

@Serializable
class TmdbSeason(
    val episodes: List<TmdbEpisode> = emptyList(),
)

@Serializable
class TmdbEpisode(
    @SerialName("episode_number") val episodeNumber: Int,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("still_path") val stillPath: String? = null,
    @SerialName("air_date") val airDate: String? = null,
)

@Serializable
class TmdbMovie(
    val overview: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
)
