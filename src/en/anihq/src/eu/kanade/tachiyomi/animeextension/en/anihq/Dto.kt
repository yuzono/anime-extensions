package eu.kanade.tachiyomi.animeextension.en.anihq

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SearchResponseDto(val data: SearchDataDto)

@Serializable
class SearchDataDto(
    val html: String,
    @SerialName("max_pages") val maxPages: Int,
    @SerialName("current_page") val currentPage: Int,
)

@Serializable
class RecommendedResponseDto(
    @SerialName("result") val html: String,
)

@Serializable
class EpisodeResponseDto(val data: EpisodeDataDto)

@Serializable
class EpisodeDataDto(val episodes: List<EpisodeItemDto>)

@Serializable
class EpisodeItemDto(
    val url: String,
    val released: String,
)
