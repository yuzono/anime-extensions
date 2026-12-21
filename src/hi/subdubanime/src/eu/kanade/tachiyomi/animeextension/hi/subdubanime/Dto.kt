package eu.kanade.tachiyomi.animeextension.hi.subdubanime

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class CatalogResponse(
    val success: Boolean = false,
    val data: CatalogData? = null,
)

@Serializable
class CatalogData(
    val movies: Map<String, CatalogEntry> = emptyMap(),
    val series: Map<String, CatalogEntry> = emptyMap(),
    val dramas: Map<String, CatalogEntry> = emptyMap(),
)

@Serializable
class CatalogEntry(
    val title: String,
    val language: String? = null,
    val status: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    @SerialName("TMDB_DATA") val tmdbData: TmdbData? = null,
    @SerialName("IMAGES") val images: Images? = null,
    val seasons: Map<String, SeasonInfo>? = null,
    val rid: String? = null,
)

@Serializable
class TmdbData(
    val genres: List<String>? = null,
    val synopsis: String? = null,
    val overview: String? = null,
    val rating: String? = null,
    val releaseDate: String? = null,
)

@Serializable
class Images(
    val poster: String? = null,
    val backdrop: String? = null,
)

@Serializable
class SeasonInfo(
    val status: String? = null,
    val totalEpisodes: Int = 0,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val rid: Map<String, String>? = null,
)

@Serializable
class StreamResponse(
    val success: Boolean = false,
    val data: StreamData? = null,
    val error: String? = null,
)

@Serializable
class StreamData(
    val dataId: String? = null,
    val qid: Int? = null,
    val format: String? = null,
    val ranges: String? = null,
)

@Serializable
class RumbleVideo(
    val ua: RumbleFiles? = null,
)

@Serializable
class RumbleFiles(
    val tar: Map<String, RumbleFile>? = null,
    val mp4: Map<String, RumbleFile>? = null,
)

@Serializable
class RumbleFile(
    val url: String,
    val meta: RumbleMeta? = null,
)

@Serializable
class RumbleMeta(
    val bitrate: Int? = null,
)
