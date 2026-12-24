package eu.kanade.tachiyomi.animeextension.hi.animedekho

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SnapshotDto(
    val type: String? = null,
    val title: String,
    val poster: String? = null,
    val year: Int? = null,
    val rating: Double? = null,
    val audio: String? = null,
    val genres: List<String> = emptyList(),
)

@Serializable
class SeasonTabDto(
    val season: Int,
)

@Serializable
class EpisodesResponse(
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    val id: Int,
    val season: Int,
    val episode: Float,
    val name: String? = null,
    val label: String? = null,
    val special: Boolean = false,
    val url: String,
)

@Serializable
class WatchRequest(
    @SerialName("post_id") val postId: Int,
    @SerialName("episode_id") val episodeId: Int,
)

@Serializable
class WatchResponse(
    val gated: Boolean = false,
    val gate: String? = null,
    val sources: List<SourceDto> = emptyList(),
)

@Serializable
class SourceDto(
    val kind: String? = null,
    val server: String,
    val language: String? = null,
    val quality: String? = null,
    val embed: String,
)
