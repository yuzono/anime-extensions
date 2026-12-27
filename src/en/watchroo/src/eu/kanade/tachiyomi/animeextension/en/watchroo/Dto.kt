package eu.kanade.tachiyomi.animeextension.en.watchroo

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val IMAGE_URL = "https://image.tmdb.org/t/p/w500"

private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

// Titles update in parallel, and SimpleDateFormat isn't thread-safe.
private fun parseDate(date: String?): Long = synchronized(dateFormat) { dateFormat.tryParse(date) }

private fun String?.toImageUrl(): String? = this?.takeIf { it.isNotEmpty() }?.let { IMAGE_URL + it }

@Serializable
class PageDto(
    val page: Int,
    @SerialName("total_pages") val totalPages: Int,
    val results: List<ItemDto>,
)

@Serializable
class ItemDto(
    private val id: Long,
    private val title: String? = null,
    private val name: String? = null,
    @SerialName("media_type") private val mediaType: String? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
    @SerialName("backdrop_path") private val backdropPath: String? = null,
) {
    /** [defaultType] is used for discover results, which have no `media_type`. Search results include people: they are dropped. */
    fun toSAnime(defaultType: String?): SAnime? {
        val type = mediaType ?: defaultType
        if (type != MOVIE && type != TV) return null
        val displayTitle = (if (type == MOVIE) title else name)?.ifBlank { null } ?: return null
        return SAnime.create().apply {
            url = "/$type/$id"
            title = displayTitle
            thumbnail_url = (posterPath ?: backdropPath).toImageUrl()
        }
    }
}

@Serializable
class NameDto(val name: String)

@Serializable
class CrewDto(val name: String, val job: String? = null)

@Serializable
class CreditsDto(val crew: List<CrewDto> = emptyList())

@Serializable
class MovieDto(
    private val title: String,
    private val tagline: String? = null,
    private val overview: String? = null,
    private val status: String? = null,
    private val runtime: Int? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("vote_average") private val voteAverage: Double? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
    private val genres: List<NameDto> = emptyList(),
    @SerialName("production_companies") private val companies: List<NameDto> = emptyList(),
    private val credits: CreditsDto? = null,
) {
    fun toSAnime(anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = this@MovieDto.title
        thumbnail_url = posterPath.toImageUrl() ?: anime.thumbnail_url
        genre = genres.joinToString { it.name }.ifEmpty { null }
        author = credits?.crew?.filter { it.job == "Director" }?.joinToString { it.name }?.ifEmpty { null }
        artist = companies.joinToString { it.name }.ifEmpty { null }
        status = if (this@MovieDto.status == "Released") SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildDescription(
            tagline = tagline,
            overview = overview,
            facts = listOf(
                "Released" to releaseDate,
                "Runtime" to runtime?.takeIf { it > 0 }?.let { "$it min" },
                "Rating" to voteAverage?.formatRating(),
            ),
        )
        initialized = true
    }
}

@Serializable
class SeasonSummaryDto(@SerialName("season_number") val seasonNumber: Int)

@Serializable
class TvDto(
    private val name: String,
    private val tagline: String? = null,
    private val overview: String? = null,
    private val status: String? = null,
    @SerialName("first_air_date") private val firstAirDate: String? = null,
    @SerialName("vote_average") private val voteAverage: Double? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
    private val genres: List<NameDto> = emptyList(),
    @SerialName("created_by") private val createdBy: List<NameDto> = emptyList(),
    private val networks: List<NameDto> = emptyList(),
    val seasons: List<SeasonSummaryDto> = emptyList(),
) {
    fun toSAnime(anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = this@TvDto.name
        thumbnail_url = posterPath.toImageUrl() ?: anime.thumbnail_url
        genre = genres.joinToString { it.name }.ifEmpty { null }
        author = createdBy.joinToString { it.name }.ifEmpty { null }
        artist = networks.joinToString { it.name }.ifEmpty { null }
        status = when (this@TvDto.status) {
            "Ended", "Canceled" -> SAnime.COMPLETED
            "Returning Series", "In Production", "Planned", "Pilot" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildDescription(
            tagline = tagline,
            overview = overview,
            facts = listOf(
                "First aired" to firstAirDate,
                "Seasons" to seasons.count { it.seasonNumber > 0 }.takeIf { it > 0 }?.toString(),
                "Rating" to voteAverage?.formatRating(),
            ),
        )
        initialized = true
    }
}

@Serializable
class SeasonDto(val episodes: List<EpisodeDto> = emptyList())

@Serializable
class EpisodeDto(
    @SerialName("episode_number") val episodeNumber: Int,
    @SerialName("season_number") val seasonNumber: Int,
    @SerialName("air_date") val airDate: String? = null,
    private val name: String? = null,
    private val overview: String? = null,
    @SerialName("still_path") private val stillPath: String? = null,
) {
    fun toSEpisode(showId: String, number: Int): SEpisode = SEpisode.create().apply {
        url = "/player?type=tv&tv_id=$showId&season_no=$seasonNumber&episode_no=$episodeNumber"
        val episodeName = this@EpisodeDto.name?.ifBlank { null }
        name = buildString {
            append("S$seasonNumber E$episodeNumber")
            if (episodeName != null) append(" - $episodeName")
        }
        episode_number = number.toFloat()
        date_upload = parseDate(airDate)
        summary = overview?.ifBlank { null }
        preview_url = stillPath.toImageUrl()
    }
}

fun movieEpisode(id: String, releaseDate: String?): SEpisode = SEpisode.create().apply {
    url = "/player?type=movie&id=$id"
    name = "Movie"
    episode_number = 1F
    date_upload = parseDate(releaseDate)
}

private fun Double.formatRating(): String? = takeIf { it > 0 }?.let { "%.1f/10".format(Locale.ROOT, it) }

private fun buildDescription(tagline: String?, overview: String?, facts: List<Pair<String, String?>>): String = buildString {
    if (!tagline.isNullOrBlank()) append(tagline).append("\n\n")
    if (!overview.isNullOrBlank()) append(overview).append("\n\n")
    facts.forEach { (label, value) ->
        if (!value.isNullOrBlank()) append("$label: $value\n")
    }
}.trim()

const val MOVIE = "movie"
const val TV = "tv"
