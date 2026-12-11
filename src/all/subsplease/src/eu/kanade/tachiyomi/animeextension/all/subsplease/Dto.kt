package eu.kanade.tachiyomi.animeextension.all.subsplease

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class ScheduleDto(
    val schedule: Map<String, List<ScheduleItemDto>>,
)

@Serializable
class ScheduleItemDto(
    val title: String,
    val page: String,
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
class ReleaseDto(
    val show: String,
    val page: String? = null,
    val episode: String,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    val downloads: List<DownloadDto> = emptyList(),
)

@Serializable
class DownloadDto(
    val res: String,
    val magnet: String,
)
