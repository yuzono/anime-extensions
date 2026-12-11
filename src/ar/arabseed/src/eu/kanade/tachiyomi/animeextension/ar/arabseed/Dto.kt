package eu.kanade.tachiyomi.animeextension.ar.arabseed

import kotlinx.serialization.Serializable

/** What [ArabSeed.fetchVideoList] needs to ask the site for one server's embed in each quality. */
@Serializable
class ServerData(
    val watchUrl: String,
    val postId: String,
    val server: String,
    val csrfToken: String,
    val qualities: List<String>,
)

@Serializable
class WatchServerResponse(
    val type: String,
    val server: String? = null,
)

@Serializable
class SeasonEpisodesResponse(
    val html: String = "",
    val hasmore: Boolean = false,
)
