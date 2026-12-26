package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
class MirrorResponse(
    val success: Boolean,
    // An error message string when success is false
    val data: JsonElement? = null,
)

@Serializable
class MirrorData(
    val links: List<Mirror> = emptyList(),
)

@Serializable
class Mirror(
    val name: String,
    val url: String,
)

@Serializable
class FileLink(
    val server: String,
    val label: String,
    val url: String,
)
