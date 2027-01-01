package eu.kanade.tachiyomi.animeextension.hi.animevilla

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SearchRequestDto(
    val keyword: String,
    val query: String,
    val single: SingleDto,
    val tax: List<String> = emptyList(),
)

@Serializable
class SingleDto(
    val paged: Int,
    @SerialName("orderby") val orderBy: String,
    @SerialName("meta_key") val metaKey: String? = null,
    val order: String = "desc",
)

@Serializable
class SearchResponseDto(
    val data: String,
    val pages: Int = 1,
)
