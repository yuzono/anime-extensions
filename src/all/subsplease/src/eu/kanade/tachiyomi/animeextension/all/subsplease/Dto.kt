package eu.kanade.tachiyomi.animeextension.all.subsplease

import eu.kanade.tachiyomi.animesource.model.SAnime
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
) {
    fun toSAnime(baseUrl: String) = SAnime.create().apply {
        this.title = this@ScheduleItemDto.title
        url = "/shows/$page"
        thumbnail_url = imageUrl.toThumbnailUrl(baseUrl)
    }
}

@Serializable
class ReleaseDto(
    val show: String,
    val page: String? = null,
    val episode: String,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    val downloads: List<DownloadDto> = emptyList(),
) {
    fun toSAnime(baseUrl: String): SAnime? {
        val page = page ?: return null
        return SAnime.create().apply {
            title = show
            url = "/shows/$page"
            thumbnail_url = imageUrl.toThumbnailUrl(baseUrl)
        }
    }
}

@Serializable
class DownloadDto(
    val res: String,
    val magnet: String,
)

private fun String?.toThumbnailUrl(baseUrl: String): String? = this?.takeIf { it.isNotBlank() }?.let { "$baseUrl$it" }
