package eu.kanade.tachiyomi.animeextension.en.onetouchtv

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
class ResultDto<T>(val result: T)

@Serializable
class HomeDto(val recents: List<TitleDto>)

@Serializable
class TitleDto(
    private val id: String,
    private val title: String,
    private val image: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id
        title = this@TitleDto.title.trim()
        thumbnail_url = image
    }
}

@Serializable
class DetailDto(
    private val id: String,
    private val title: String,
    private val type: String? = null,
    private val image: String? = null,
    private val poster: String? = null,
    private val description: String? = null,
    private val otherTitles: List<String>? = null,
    private val country: String? = null,
    private val year: String? = null,
    private val rating: Float? = null,
    private val releaseDate: String? = null,
    private val genres: List<String>? = null,
    private val status: String? = null,
    private val director: List<String>? = null,
    private val screenwriter: List<String>? = null,
    private val actors: List<ActorDto>? = null,
    private val episodes: List<EpisodeDto>? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id
        title = this@DetailDto.title.trim()
        thumbnail_url = image ?: poster
        background_url = poster
        author = director?.joinToString()?.ifEmpty { null }
        artist = screenwriter?.joinToString()?.ifEmpty { null }
        genre = genres?.distinct()?.joinToString { it.capitalizeWords() }
        status = when (this@DetailDto.status) {
            "completed" -> SAnime.COMPLETED
            "ongoing" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@DetailDto.description?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it, "\n\n") }
            appendField("Type", type?.capitalizeWords())
            appendField("Country", country?.capitalizeWords())
            appendField("Year", year)
            // Already a formatted date for the older titles
            appendField("Released", releaseDate?.substringBefore("T"))
            appendField("Rating", rating?.takeIf { it > 0 }?.toString())
            appendField("Cast", actors?.mapNotNull { it.name }?.take(MAX_CAST)?.joinToString())
            appendField("Other titles", otherTitles?.joinToString())
        }.trim()
    }

    fun toSEpisodes(): List<SEpisode> = episodes.orEmpty()
        .map { it.toSEpisode(id, isMovie = type == "movie" && episodes?.size == 1) }
        .sortedByDescending { it.episode_number }

    private fun StringBuilder.appendField(name: String, value: String?) {
        if (!value.isNullOrBlank()) append(name, ": ", value, "\n")
    }

    private fun String.capitalizeWords() = split(" ").joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
}

@Serializable
class ActorDto(val name: String? = null)

@Serializable
class EpisodeDto(
    private val episode: String,
    private val playId: String,
    @SerialName("released_at") private val releasedAt: String? = null,
) {
    fun toSEpisode(titleId: String, isMovie: Boolean) = SEpisode.create().apply {
        url = "$titleId/$playId"
        name = if (isMovie) "Movie" else "Episode $episode"
        episode_number = episode.toFloatOrNull() ?: -1f
        date_upload = dateFormat.tryParse(releasedAt)
    }
}

@Serializable
class StreamDto(
    val sources: List<SourceDto>? = null,
    val track: List<TrackDto>? = null,
)

@Serializable
class SourceDto(
    val name: String,
    val type: String? = null,
    val url: String,
    val headers: Map<String, String>? = null,
)

@Serializable
class TrackDto(
    val file: String? = null,
    private val name: String? = null,
    private val code: String? = null,
) {
    /** The site's names are partly misspelled, and the app selects subtitles by them. */
    val label get() = code?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }?.ifEmpty { null } ?: name ?: "Subtitle"
}

/** What a hoster needs to list its videos, so the rate-limited API isn't asked twice. */
@Serializable
class HosterData(
    val source: SourceDto,
    val tracks: List<TrackDto>,
)

private const val MAX_CAST = 10

private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}
