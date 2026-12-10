package eu.kanade.tachiyomi.animeextension.pt.animesfhd

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SeriesPageDto(
    val series: List<SeriesDto> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
class SeriesDto(
    val id: Long,
    val title: String,
    val description: String? = null,
    @SerialName("cover_image") val coverImage: String? = null,
    @SerialName("backdrop_image") val backdropImage: String? = null,
    val genre: String? = null,
    val status: String? = null,
    val category: String? = null,
    val year: Int? = null,
    val studio: String? = null,
    @SerialName("alt_titles") val altTitles: String? = null,
) {
    fun toSAnime(heading: String? = null) = SAnime.create().apply {
        url = id.toString()
        title = buildString {
            append(heading?.takeIf { it.isNotBlank() } ?: this@SeriesDto.title)
            if (category == "dublado") append(" (Dublado)")
        }
        thumbnail_url = coverImage?.takeIf { it.isNotBlank() }
        // Every entry carries its own background: entries without one end up sharing an image cache key in some apps.
        background_url = backdropImage?.takeIf { it.isNotBlank() } ?: thumbnail_url
        description = buildString {
            this@SeriesDto.description?.takeIf { it.isNotBlank() }?.let { append(it) }
            val extra = listOfNotNull(
                year?.let { "Ano: $it" },
                altTitles?.takeIf { it.isNotBlank() && it != this@SeriesDto.title }?.let { "Outros nomes: $it" },
            )
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.ifEmpty { null }
        genre = this@SeriesDto.genre?.takeIf { it.isNotBlank() }
        author = studio?.takeIf { it.isNotBlank() }
        status = when (this@SeriesDto.status?.lowercase()) {
            "completed", "completo", "finalizado" -> SAnime.COMPLETED
            "ongoing", "airing", "em lançamento", "lancando" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }
}

@Serializable
class SeriesDetailDto(
    val series: SeriesDto,
    val episodes: List<EpisodeDto> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("episode_count") val episodeCount: Int? = null,
    val seo: SeoDto? = null,
    val versions: List<VersionDto> = emptyList(),
    val collection: List<SeriesDto> = emptyList(),
)

/** Another season or audio version of the same title on the site. */
@Serializable
class VersionDto(
    @SerialName("series_id") val seriesId: Long,
    val title: String,
    @SerialName("season_label") val seasonLabel: String? = null,
    val audio: String? = null,
    @SerialName("cover_image") val coverImage: String? = null,
    @SerialName("backdrop_image") val backdropImage: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = seriesId.toString()
        // Each season has its own poster and background on the site.
        thumbnail_url = coverImage?.takeIf { it.isNotBlank() }
        background_url = backdropImage?.takeIf { it.isNotBlank() } ?: thumbnail_url
        title = buildString {
            append(this@VersionDto.title)
            seasonLabel?.takeIf { it.isNotBlank() }?.let { append(" - ").append(it) }
            if (audio == "dublado") append(" (Dublado)")
        }
    }
}

@Serializable
class SeoDto(
    val heading: String? = null,
)

@Serializable
class EpisodeDto(
    val id: Long,
    @SerialName("episode_number") private val number: Float? = null,
    val title: String? = null,
    @SerialName("tmdb_title") val tmdbTitle: String? = null,
    val description: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("aired_at") val airedAt: String? = null,
) {
    val episodeNumber get() = number ?: 0f
}

@Serializable
class EpisodeDetailDto(
    val episode: EpisodeInfoDto,
    val sources: List<SourceDto> = emptyList(),
)

@Serializable
class EpisodeInfoDto(
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
    val mal: MalDto? = null,
    @SerialName("series_category") val seriesCategory: String? = null,
)

@Serializable
class MalDto(
    val id: Long = 0,
    val episode: Int = 0,
)

/** Answer of the extra subtitled player (/api/v/s18). */
@Serializable
class ExtraSourceDto(
    val available: Boolean = false,
    val url: String = "",
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
)

@Serializable
class SkipDto(
    val intro: SkipRangeDto? = null,
    val outro: SkipRangeDto? = null,
)

@Serializable
class SkipRangeDto(
    val start: Double = 0.0,
    val end: Double = 0.0,
)

@Serializable
class SourceDto(
    val label: String? = null,
    val url: String = "",
    val audio: String? = null,
    @SerialName("native_video") val nativeVideo: Boolean = false,
    // Subtitle file of this player, when it is served apart from the video.
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
)
