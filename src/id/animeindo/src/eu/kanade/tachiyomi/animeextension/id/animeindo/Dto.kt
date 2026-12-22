package eu.kanade.tachiyomi.animeextension.id.animeindo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray

@Serializable
class WatchSnapshotDto(val data: WatchDataDto)

// Livewire stores a list as `[items, metadata]`, and every item in it the same way
@Serializable
class WatchDataDto(val videos: JsonArray)

@Serializable
class PlayerDto(val label: String, val link: String)

@Serializable
class LivewireRequestDto(
    @SerialName("_token") val token: String,
    val components: List<LivewireComponentDto>,
)

@Serializable
class LivewireComponentDto(
    val snapshot: String,
    val updates: Map<String, String>,
    val calls: List<LivewireCallDto>,
)

@Serializable
class LivewireCallDto(
    val path: String,
    val method: String,
    val params: List<String>,
)

@Serializable
class LivewireResponseDto(val components: List<LivewireResultDto>)

@Serializable
class LivewireResultDto(val effects: LivewireEffectsDto)

@Serializable
class LivewireEffectsDto(val html: String)
