package eu.kanade.tachiyomi.animeextension.en.flixhub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SearchResponse(
    val results: List<SearchResult>? = null,
)

@Serializable
class SearchResult(
    val title: String? = null,
    val poster: String? = null,
    @SerialName("is_available") val isAvailable: Boolean? = null,
    @SerialName("watch_url") val watchUrl: String? = null,
)
