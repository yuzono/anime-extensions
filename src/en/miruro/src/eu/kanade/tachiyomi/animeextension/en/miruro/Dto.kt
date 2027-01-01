package eu.kanade.tachiyomi.animeextension.en.miruro

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class AnimeListDto(
    val data: List<AnimeDto>,
    @SerialName("next_cursor") val nextCursor: String? = null,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
class AnimeDto(
    val id: String,
    @SerialName("external_ids") val externalIds: ExternalIdsDto? = null,
    val title: TitleDto,
    val format: String? = null,
    val status: String? = null,
    val season: String? = null,
    @SerialName("season_year") val seasonYear: Int? = null,
    @SerialName("episode_count") val episodeCount: Int? = null,
    @SerialName("average_score") val averageScore: Int? = null,
    @SerialName("is_adult") val isAdult: Boolean = false,
    val description: String? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("banner_url") val bannerUrl: String? = null,
    @SerialName("next_airing") val nextAiring: NextAiringDto? = null,
    @SerialName("alternate_titles") val alternateTitles: List<AlternateTitleDto> = emptyList(),
    val genres: List<String> = emptyList(),
    val studios: List<StudioDto> = emptyList(),
) {
    val anilistId: String?
        get() = externalIds?.anilist?.firstOrNull { id -> id.isNotEmpty() && id.all { it.isDigit() } }
}

@Serializable
class ExternalIdsDto(
    val anilist: List<String> = emptyList(),
)

@Serializable
class TitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
)

@Serializable
class AlternateTitleDto(
    val value: String,
    val kind: String? = null,
)

@Serializable
class StudioDto(
    val name: String,
    @SerialName("is_main") val isMain: Boolean = false,
    @SerialName("is_animation_studio") val isAnimationStudio: Boolean = false,
)

@Serializable
class NextAiringDto(
    @SerialName("episode_number") val episodeNumber: Int? = null,
)

@Serializable
class ScheduleDto(
    val data: List<ScheduleEntryDto>,
    val included: ScheduleIncludedDto? = null,
)

@Serializable
class ScheduleEntryDto(
    @SerialName("anime_id") val animeId: String,
    @SerialName("air_at") val airAt: String,
)

@Serializable
class ScheduleIncludedDto(
    val anime: List<AnimeDto> = emptyList(),
)

@Serializable
class RelatedListDto(
    val data: List<RelatedDto>,
)

@Serializable
class RelatedDto(
    val anime: AnimeDto? = null,
)

@Serializable
class IdentitiesRequestDto(
    val ids: List<String>,
)

@Serializable
class IdentitiesDto(
    val data: Map<String, IdentityDto>,
)

@Serializable
class IdentityDto(
    @SerialName("anime_id") val animeId: String,
)

@Serializable
class EpisodeListDto(
    val data: List<EpisodeDto>,
)

@Serializable
class EpisodeDto(
    @SerialName("episode_number") val number: Int,
    val kind: String? = null,
    @SerialName("canon_type") val canonType: String? = null,
    val title: String? = null,
    @SerialName("aired_on") val airedOn: String? = null,
)

@Serializable
class PlaybackDto(
    val tracks: List<TrackDto> = emptyList(),
)

@Serializable
class TrackDto(
    val track: String,
    val providers: List<ProviderDto> = emptyList(),
)

@Serializable
class ProviderDto(
    val provider: String,
    val intro: SkipDto? = null,
    val outro: SkipDto? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
    val thumbnails: ThumbnailsDto? = null,
    val servers: List<ServerDto> = emptyList(),
)

@Serializable
class SkipDto(
    val start: Double? = null,
    val end: Double? = null,
)

@Serializable
class SubtitleDto(
    val label: String? = null,
    val language: String? = null,
    val file: String,
)

@Serializable
class ThumbnailsDto(
    val vtt: String? = null,
)

@Serializable
class ServerDto(
    val server: String,
    val headers: Map<String, String> = emptyMap(),
    val streams: List<StreamDto> = emptyList(),
)

@Serializable
class StreamDto(
    val url: String,
    val format: String? = null,
    val quality: String? = null,
)

/** What a [eu.kanade.tachiyomi.animesource.model.Hoster] needs to build its videos. */
@Serializable
class HosterDataDto(
    val name: String,
    val headers: Map<String, String>,
    val streams: List<StreamDto>,
    val subtitles: List<SubtitleDto>,
    val intro: SkipDto? = null,
    val outro: SkipDto? = null,
    val thumbnails: String? = null,
)

/** Episode url data from before the rewrite. */
@Serializable
class LegacyEpisodeDto(
    val anilistId: Int? = null,
)
