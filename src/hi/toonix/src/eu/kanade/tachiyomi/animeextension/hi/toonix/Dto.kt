package eu.kanade.tachiyomi.animeextension.hi.toonix

import kotlinx.serialization.Serializable

@Serializable
class EpisodeRefsDto(val episodeRefs: List<String>)

@Serializable
class PlayerDto(
    val servers: List<ServerDto>,
    val legacySrc: String? = null,
)

@Serializable
class ServerDto(
    val src: String? = null,
    val versions: List<VersionDto> = emptyList(),
    val embedSrc: String? = null,
)

@Serializable
class VersionDto(
    val label: String? = null,
    val src: String,
)

@Serializable
class QualitiesDto(val qualities: List<QualityDto> = emptyList())

@Serializable
class QualityDto(
    val label: String? = null,
    val src: String,
)
