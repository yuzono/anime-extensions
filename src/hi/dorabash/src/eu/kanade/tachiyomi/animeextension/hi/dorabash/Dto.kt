package eu.kanade.tachiyomi.animeextension.hi.dorabash

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class EpisodesResponse(
    val data: EpisodesData,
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
