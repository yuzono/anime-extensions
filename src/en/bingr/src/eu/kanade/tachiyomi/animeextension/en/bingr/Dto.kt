package eu.kanade.tachiyomi.animeextension.en.bingr

import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
class AnimePageDto(
    private val page: Int? = null,
    @SerialName("total_pages") private val totalPages: Int? = null,
    private val results: List<AnimeDto> = emptyList(),
) {
    fun toAnimesPage(): AnimesPage {
        val hasNextPage = if (page != null && totalPages != null) page < totalPages else results.size >= PAGE_SIZE
        return AnimesPage(results.map { it.toSAnime() }, hasNextPage)
    }

    companion object {
        private const val PAGE_SIZE = 20
    }
}

@Serializable
class AnimeDto(
    private val id: Long,
    private val title: String,
    private val poster: String? = null,
    private val rating: Float? = null,
    private val overview: String? = null,
    private val year: Int? = null,
    private val format: String? = null,
    private val season: String? = null,
    private val status: String? = null,
    private val genres: List<String>? = null,
    private val studios: List<String>? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id.toString()
        title = this@AnimeDto.title
        thumbnail_url = poster
        description = buildString {
            overview?.let { append(it) }
            rating?.let { append("\n\nRating: $it/10") }
            year?.let { append("\nYear: $it") }
            format?.let { append("\nFormat: $it") }
            season?.let { append("\nSeason: $it") }
        }.trim()
        genre = genres?.joinToString()
        author = studios?.takeIf { it.isNotEmpty() }?.joinToString()
        status = when (this@AnimeDto.status?.uppercase()) {
            "RELEASING", "AIRING", "ONGOING" -> SAnime.ONGOING
            "FINISHED", "COMPLETED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            "HIATUS" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
    }
}

@Serializable
class EpisodesDto(
    private val total: Int? = null,
    private val status: String? = null,
    private val nextAiringEpisode: NextAiringDto? = null,
    val season: Int? = null,
    val episodes: List<EpisodeDto> = emptyList(),
    @SerialName("has_next_page") val hasNextPage: Boolean = false,
) {
    /** The last episode that has aired; the site also lists placeholders for upcoming ones. */
    val lastAired: Int?
        get() = when {
            status == "NOT_YET_RELEASED" -> 0
            nextAiringEpisode != null -> nextAiringEpisode.episode - 1
            else -> total
        }
}

@Serializable
class NextAiringDto(val episode: Int)

@Serializable
class EpisodeDto(
    private val episode: Int,
    private val title: String? = null,
    @SerialName("air_date") private val airDate: String? = null,
) {
    fun toSEpisode(animeId: String, season: Int) = SEpisode.create().apply {
        url = "$animeId/$season/$episode"
        name = "Episode $episode".let { base ->
            if (title.isNullOrBlank() || title.equals(base, ignoreCase = true)) base else "$base: $title"
        }
        episode_number = episode.toFloat()
        date_upload = DATE_FORMAT.tryParse(airDate)
    }

    companion object {
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}

/** Props of the watch page's player. */
@Serializable
class PlayerDto(
    val media: MediaDto,
    val sealed: String,
    val token: String,
)

@Serializable
class MediaDto(
    private val kind: String,
    private val tmdbId: JsonPrimitive? = null,
    private val anilistId: JsonPrimitive? = null,
    private val malId: JsonPrimitive? = null,
    private val season: JsonPrimitive? = null,
    private val episode: JsonPrimitive? = null,
    private val audio: String? = null,
) {
    /** Query parameters of the site's `/api/sources` endpoint, in the order its player sends them. */
    fun toSourcesQuery(token: String, provider: String): List<Pair<String, String>> = listOfNotNull(
        "kind" to kind,
        "t" to token,
        "provider" to provider,
        tmdbId?.contentOrNull?.let { "tmdb" to it },
        anilistId?.contentOrNull?.let { "anilist" to it },
        malId?.contentOrNull?.let { "mal" to it },
        season?.contentOrNull?.let { "s" to it },
        episode?.contentOrNull?.let { "e" to it },
        audio?.let { "audio" to it },
    )
}

@Serializable
class SourcesDto(
    val provider: ServerDto? = null,
    val servers: List<ServerDto> = emptyList(),
    val streams: List<StreamDto> = emptyList(),
)

@Serializable
class ServerDto(
    val id: String,
    val label: String,
)

@Serializable
class StreamDto(
    val url: String,
    val type: String? = null,
    val quality: String? = null,
    private val subtitles: List<SubtitleDto> = emptyList(),
) {
    fun subtitleTracks() = subtitles.map { Track(it.url, it.label ?: it.lang ?: "Unknown") }
}

@Serializable
class SubtitleDto(
    val url: String,
    val label: String? = null,
    val lang: String? = null,
)

/** What a hoster needs to load its videos: the initial payload of the watch page, or the url to request one. */
@Serializable
class HosterData(
    val sourcesUrl: String,
    val sealed: String? = null,
)
