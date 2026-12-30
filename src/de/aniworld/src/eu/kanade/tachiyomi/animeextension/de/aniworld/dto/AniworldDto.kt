package eu.kanade.tachiyomi.animeextension.de.aniworld.dto

import kotlinx.serialization.Serializable

@Serializable
class SearchDto(
    val shows: List<SearchItem>,
)

@Serializable
class SearchItem(
    val name: String,
    val url: String,
    val poster: String? = null,
)
