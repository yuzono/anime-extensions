package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SearchResponse(
    val result: String? = null,
)

@Serializable
class EpisodesResponse(
    val data: EpisodesData? = null,
)

@Serializable
class EpisodesData(
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    val url: String,
    val number: String? = null,
    val title: String? = null,
    @SerialName("meta_number") val metaNumber: String? = null,
)
