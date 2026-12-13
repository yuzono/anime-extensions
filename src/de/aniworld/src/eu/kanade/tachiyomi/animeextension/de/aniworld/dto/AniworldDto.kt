package eu.kanade.tachiyomi.animeextension.de.aniworld.dto

import kotlinx.serialization.Serializable

@Serializable
data class SearchDto(
    val shows: List<SearchItem> = emptyList(),
)

@Serializable
data class SearchItem(
    val name: String,
    val poster: String,
    val url: String,

)
