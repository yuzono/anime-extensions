package eu.kanade.tachiyomi.animeextension.es.doramasflix

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ============================== Variables ===============================

@Serializable
class DoramaListVariables(
    val page: Int,
    val limit: Int,
    val sort: String,
    val filter: DoramaFilter,
)

@Serializable
class DoramaFilter(
    val isTVShow: Boolean,
    val genreSlug: String? = null,
)

@Serializable
class MovieListVariables(
    val page: Int,
    val limit: Int,
    val sort: String,
    val filter: MovieFilter,
)

@Serializable
class MovieFilter(val genreSlug: String? = null)

@Serializable
class SearchVariables(
    val input: String,
    val page: Int,
    val perPage: Int,
)

@Serializable
class SlugVariables(val slug: String)

@Serializable
class IdVariables(val id: String)

@Serializable
class EpisodesVariables(
    @SerialName("serie_id") val serieId: String,
    @SerialName("season_number") val seasonNumber: Int,
    val page: Int,
    val limit: Int,
)

// ================================ Lists =================================

@Serializable
class PaginationDoramaData(val paginationDorama: MediaPage)

@Serializable
class PaginationMovieData(val paginationMovie: MediaPage)

@Serializable
class SearchData(
    val searchFullDoramas: MediaPage,
    val searchFullMovies: MediaPage,
)

@Serializable
class MediaPage(
    val pageInfo: PageInfo,
    val items: List<MediaItem>,
)

@Serializable
class PageInfo(val hasNextPage: Boolean)

@Serializable
class MediaItem(
    @SerialName("_id") val id: String,
    val slug: String,
    val name: String,
    @SerialName("name_es") val nameEs: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val poster: String? = null,
)

// =============================== Details ================================

@Serializable
class DoramaDetailsData(val detailDorama: DoramaDetails?)

@Serializable
class MovieDetailsData(val detailMovie: MovieDetails?)

@Serializable
class NamedItem(val name: String? = null)

@Serializable
class DoramaDetails(
    @SerialName("_id") val id: String,
    val name: String,
    @SerialName("name_es") val nameEs: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    val overview: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val poster: String? = null,
    val isFinish: Boolean? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    val genres: List<NamedItem>? = null,
    val networks: List<NamedItem>? = null,
    val cast: List<NamedItem>? = null,
    val seasons: List<SeasonItem>? = null,
)

@Serializable
class SeasonItem(
    @SerialName("season_number") val seasonNumber: Int,
    val emision: Boolean? = null,
)

@Serializable
class MovieDetails(
    @SerialName("_id") val id: String,
    val name: String,
    @SerialName("name_es") val nameEs: String? = null,
    val overview: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val poster: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val genres: List<NamedItem>? = null,
    val networks: List<NamedItem>? = null,
    val cast: List<NamedItem>? = null,
)

// =============================== Episodes ===============================

@Serializable
class EpisodesData(val paginationEpisode: EpisodePage)

@Serializable
class EpisodePage(
    val pageInfo: PageInfo,
    val items: List<EpisodeItem>,
)

@Serializable
class EpisodeItem(
    val slug: String,
    @SerialName("name_es") val nameEs: String? = null,
    val name: String? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("air_date") val airDate: String? = null,
)

@Serializable
class EpisodeDetailsData(val detailEpisode: IdItem?)

@Serializable
class MovieIdData(val detailMovie: IdItem?)

@Serializable
class IdItem(@SerialName("_id") val id: String)

// ================================ Links =================================

@Serializable
class EpisodeLinksData(val getEpisodeLinks: LinksOnline?)

@Serializable
class MovieLinksData(val getMovieLinks: LinksOnline?)

@Serializable
class LinksOnline(
    @SerialName("links_online") val linksOnline: List<LinkItem>? = null,
)

@Serializable
class LinkItem(
    val link: String? = null,
    val lang: String? = null,
)

@Serializable
class LinkToken(val link: String)
