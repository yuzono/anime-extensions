package eu.kanade.tachiyomi.animeextension.es.serieskao

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class EpisodeDto(val html: String)

@Serializable
class PlayerFileDto(
    @SerialName("video_language") val language: String = "",
    @SerialName("sortedEmbeds") val embeds: List<EmbedDto> = emptyList(),
)

@Serializable
class EmbedDto(
    @SerialName("servername") val server: String,
    val link: String? = null,
)
