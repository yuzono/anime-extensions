package eu.kanade.tachiyomi.animeextension.es.pandrama

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the player endpoint needs to look up a server's embed. */
@Serializable
class PlayerData(
    val post: String,
    val nume: String,
    val type: String,
    val episodeUrl: String,
)

@Serializable
class PlayerDto(
    @SerialName("embed_url") val embedUrl: String,
)
