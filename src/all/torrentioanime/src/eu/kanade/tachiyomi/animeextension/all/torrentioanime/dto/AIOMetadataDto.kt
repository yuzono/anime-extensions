package eu.kanade.tachiyomi.animeextension.all.torrentioanime.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AioMetaResponse(
    val meta: AioMeta? = null,
)

@Serializable
data class AioMeta(
    val type: String? = null,
    val released: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("_imdbId") val providerImdbId: String? = null,
    @SerialName("_kitsuId") val kitsuId: String? = null,
    val videos: List<AioVideo>? = null,
)

@Serializable
data class AioVideo(
    val id: String? = null,
    val title: String? = null,
    val name: String? = null,
    val released: String? = null,
    val overview: String? = null,
    val thumbnail: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val available: Boolean? = null,
    val imdbId: String? = null,
    val imdbSeason: Int? = null,
    val imdbEpisode: Int? = null,
)
