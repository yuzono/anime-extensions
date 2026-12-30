package eu.kanade.tachiyomi.animeextension.es.nekoanime

import kotlinx.serialization.Serializable

@Serializable
class FirstResponse(
    val servers: String,
    val randomApiKey: String,
)

@Serializable
class VideoResponse(
    val local: Boolean = false,
    // Present only when local = true
    val server: String = "",
    val slash: String = "",
    val type: String = "",
    val id: String = "",
    val numbercod: String = "",
    val session: String = "",
)

@Serializable
class HosterInternal(
    val episodeUrl: String,
    val src: String,
    val srvid: String,
    val nekocode: String,
)
