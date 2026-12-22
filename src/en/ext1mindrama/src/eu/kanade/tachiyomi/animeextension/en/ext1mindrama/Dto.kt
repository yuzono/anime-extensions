package eu.kanade.tachiyomi.animeextension.en.ext1mindrama

import kotlinx.serialization.Serializable

@Serializable
class DataDto<T>(
    val data: T,
    val pagination: PaginationDto? = null,
)

@Serializable
class PaginationDto(
    private val page: Int? = null,
    private val totalPages: Int? = null,
) {
    val hasNextPage get() = page != null && totalPages != null && page < totalPages
}

@Serializable
class DomainsDto(
    val videoDomain: String? = null,
)

@Serializable
class MovieDto(
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val category: List<String>? = null,
    val country: String? = null,
    val year: Int? = null,
    val totalEpisodes: Int? = null,
    val status: String? = null,
    val description: String? = null,
    val director: String? = null,
)

@Serializable
class EpisodeDto(
    val id: String,
    val movieId: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val title: String? = null,
    val updatedAt: String? = null,
    val servers: List<ServerDto>? = null,
)

@Serializable
class ServerDto(
    val serverName: String? = null,
    val type: String? = null,
    val fullUrl: String? = null,
    val langCode: String? = null,
    val priority: Int? = null,
    val status: String? = null,
)
