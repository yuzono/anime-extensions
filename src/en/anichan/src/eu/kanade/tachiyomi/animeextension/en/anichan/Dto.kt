package eu.kanade.tachiyomi.animeextension.en.anichan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Serializable
class EpisodesDto(
    val episodes: Int? = null,
    val sources: List<EpisodeSourceDto> = emptyList(),
    val dubAvailable: Boolean? = null,
)

@Serializable
class EpisodeSourceDto

@Serializable
class CatalogDto(
    val nextAiring: NextAiringDto? = null,
    val selfhost: JsonElement? = null,
)

@Serializable
class NextAiringDto(
    val episode: Int? = null,
)

@Serializable
class SelfhostDto(
    @SerialName("ep_meta") val epMeta: Map<String, EpisodeMetaDto>? = null,
    @SerialName("ep_filler") val epFiller: Map<String, JsonPrimitive>? = null,
)

@Serializable
class EpisodeMetaDto(
    val title: String? = null,
    val image: String? = null,
    val airDate: String? = null,
    val overview: String? = null,
)

@Serializable
class ServersDto(
    val v: Int? = null,
    val i: String? = null,
    val d: String? = null,
    val servers: List<ServerDto> = emptyList(),
)

@Serializable
class ServerDto(
    val name: String? = null,
    val label: String? = null,
    val type: String? = null,
    val stream: String? = null,
    val embed: String? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
    val intro: SkipDto? = null,
    val outro: SkipDto? = null,
)

@Serializable
class SkipDto(
    val start: Double? = null,
    val end: Double? = null,
)

@Serializable
class SubtitleDto(
    val lang: String? = null,
    val url: String? = null,
    val ass: String? = null,
)

@Serializable
class ErrorDto(
    val detail: String? = null,
)

@Serializable
class JsonLdDto(
    val name: String? = null,
    val image: String? = null,
    val description: String? = null,
    val genre: List<String>? = null,
    val datePublished: String? = null,
    val numberOfEpisodes: Int? = null,
    val aggregateRating: RatingDto? = null,
)

@Serializable
class RatingDto(
    val ratingValue: JsonPrimitive? = null,
)

/** One category (sub or dub) of a server, carried from the hoster list to its videos. */
@Serializable
class ServerSource(
    val audio: String,
    val type: String? = null,
    val stream: String? = null,
    val embed: String? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
    val intro: SkipDto? = null,
    val outro: SkipDto? = null,
)
