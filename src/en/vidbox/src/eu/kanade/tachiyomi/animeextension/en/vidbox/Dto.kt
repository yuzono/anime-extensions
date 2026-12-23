package eu.kanade.tachiyomi.animeextension.en.vidbox

import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

private const val POSTER_URL = "https://image.tmdb.org/t/p/w500"
private const val BACKDROP_URL = "https://image.tmdb.org/t/p/w1280"
private const val STILL_URL = "https://image.tmdb.org/t/p/w300"

const val MOVIE = "movie"
const val TV = "tv"

@Serializable
class TmdbPage(
    val page: Int,
    @SerialName("total_pages") val totalPages: Int,
    val results: List<TmdbItem>,
)

@Serializable
class TmdbItem(
    private val id: Long,
    @SerialName("media_type") private val mediaType: String? = null,
    private val title: String? = null,
    private val name: String? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
) {
    /** [defaultType] is used by the endpoints that return a single media type without saying it. */
    fun toSAnime(defaultType: String): SAnime? {
        val type = mediaType ?: defaultType
        if (type != MOVIE && type != TV) return null
        val itemTitle = (if (type == MOVIE) title else name)?.takeIf { it.isNotBlank() } ?: return null
        return SAnime.create().apply {
            url = "/$type/$id"
            title = itemTitle
            thumbnail_url = posterPath?.let { POSTER_URL + it }
            if (type == MOVIE) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }
}

@Serializable
class NamedDto(val name: String)

@Serializable
class CrewDto(val name: String, val job: String? = null)

@Serializable
class CreditsDto(val crew: List<CrewDto> = emptyList())

@Serializable
class MovieDetails(
    private val title: String,
    @SerialName("original_title") private val originalTitle: String? = null,
    private val overview: String? = null,
    private val tagline: String? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
    @SerialName("backdrop_path") private val backdropPath: String? = null,
    @SerialName("release_date") private val releaseDate: String? = null,
    private val runtime: Int? = null,
    @SerialName("vote_average") private val voteAverage: Double? = null,
    private val genres: List<NamedDto> = emptyList(),
    @SerialName("production_companies") private val companies: List<NamedDto> = emptyList(),
    private val credits: CreditsDto? = null,
) {
    fun toSAnime(entryUrl: String) = SAnime.create().apply {
        url = entryUrl
        title = this@MovieDetails.title
        thumbnail_url = posterPath?.let { POSTER_URL + it }
        background_url = backdropPath?.let { BACKDROP_URL + it }
        genre = genres.joinToString { it.name }.ifEmpty { null }
        author = companies.joinToString { it.name }.ifEmpty { null }
        artist = credits?.crew?.filter { it.job == "Director" }?.joinToString { it.name }?.ifEmpty { null }
        status = SAnime.COMPLETED
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildDescription(
            tagline,
            overview,
            "Original title" to originalTitle?.takeIf { it != this@MovieDetails.title },
            "Release date" to releaseDate,
            "Runtime" to runtime?.takeIf { it > 0 }?.let { "$it min" },
            "Rating" to voteAverage?.takeIf { it > 0 }?.let { "%.1f/10".format(Locale.ROOT, it) },
        )
    }
}

@Serializable
class TvDetails(
    private val name: String,
    @SerialName("original_name") private val originalName: String? = null,
    private val overview: String? = null,
    private val tagline: String? = null,
    @SerialName("poster_path") private val posterPath: String? = null,
    @SerialName("backdrop_path") private val backdropPath: String? = null,
    @SerialName("first_air_date") private val firstAirDate: String? = null,
    private val status: String? = null,
    @SerialName("vote_average") private val voteAverage: Double? = null,
    private val genres: List<NamedDto> = emptyList(),
    private val networks: List<NamedDto> = emptyList(),
    @SerialName("created_by") private val createdBy: List<NamedDto> = emptyList(),
    val seasons: List<SeasonSummary> = emptyList(),
) {
    fun toSAnime(entryUrl: String) = SAnime.create().apply {
        url = entryUrl
        title = name
        thumbnail_url = posterPath?.let { POSTER_URL + it }
        background_url = backdropPath?.let { BACKDROP_URL + it }
        genre = genres.joinToString { it.name }.ifEmpty { null }
        author = networks.joinToString { it.name }.ifEmpty { null }
        artist = createdBy.joinToString { it.name }.ifEmpty { null }
        status = when (this@TvDetails.status) {
            "Returning Series", "In Production" -> SAnime.ONGOING
            "Ended" -> SAnime.COMPLETED
            "Canceled" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        description = buildDescription(
            tagline,
            overview,
            "Original title" to originalName?.takeIf { it != name },
            "First aired" to firstAirDate,
            "Seasons" to seasons.count { it.seasonNumber > 0 }.takeIf { it > 0 }?.toString(),
            "Rating" to voteAverage?.takeIf { it > 0 }?.let { "%.1f/10".format(Locale.ROOT, it) },
        )
    }
}

@Serializable
class SeasonSummary(
    @SerialName("season_number") val seasonNumber: Int,
    @SerialName("episode_count") val episodeCount: Int = 0,
)

@Serializable
class SeasonDetails(val episodes: List<EpisodeDto> = emptyList())

@Serializable
class EpisodeDto(
    @SerialName("episode_number") val episodeNumber: Int,
    @SerialName("season_number") val seasonNumber: Int,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("still_path") private val stillPath: String? = null,
) {
    val previewUrl get() = stillPath?.let { STILL_URL + it }
}

@Serializable
class VidrockServer(
    val url: String = "",
    val language: String = "",
    val type: String = "",
)

@Serializable
class HosterData(val kind: String, val subtitles: List<SubtitleDto>)

@Serializable
class SubtitleDto(
    val label: String? = null,
    val file: String? = null,
)

private fun buildDescription(tagline: String?, overview: String?, vararg info: Pair<String, String?>) = buildString {
    tagline?.takeIf { it.isNotBlank() }?.let { append("“").append(it).append("”\n\n") }
    overview?.takeIf { it.isNotBlank() }?.let { append(it).append("\n\n") }
    info.forEach { (label, value) -> if (!value.isNullOrBlank()) append(label).append(": ").append(value).append('\n') }
}.trim().ifEmpty { null }
