package eu.kanade.tachiyomi.animeextension.hi.multimovies

import kotlinx.serialization.Serializable

/** The `data-save-title` json of a catalog card. */
@Serializable
class CardDto(
    val title: String,
    val url: String,
    val poster: String? = null,
)

/** The `watchConfig` object of a watch page. */
@Serializable
class WatchConfigDto(
    val initialServers: List<ServerDto> = emptyList(),
)

@Serializable
class ServerDto(
    val name: String = "",
    val url: String,
)

/** A Cineverse mirror, carried from the hoster list to the video list. */
@Serializable
class MirrorDto(
    val hub: String,
    val platform: String,
    val code: String,
    val url: String,
)
