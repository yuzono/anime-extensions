package eu.kanade.tachiyomi.animeextension.all.netmovie

import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
class CatalogResponse(
    val results: List<MovieItem> = emptyList(),
    private val pagination: Pagination? = null,
) {
    fun toAnimesPage(page: Int) = AnimesPage(results.mapNotNull { it.toSAnime() }, page < (pagination?.pages ?: page))
}

@Serializable
class Pagination(
    val pages: Int? = null,
)

@Serializable
class MovieDetailResponse(
    val result: MovieItem,
)

@Serializable
class MovieItem(
    @SerialName("kinopoisk_id") private val kinopoiskId: Long? = null,
    private val id: Long? = null,
    private val type: String? = null,
    private val year: Int? = null,
    @SerialName("title_ru") private val titleRu: String? = null,
    @SerialName("title_en") private val titleEn: String? = null,
    private val title: String? = null,
    private val name: String? = null,
    private val description: String? = null,
    private val poster: String? = null,
    private val duration: Int? = null,
    private val ratings: Ratings? = null,
    private val genres: List<NamedItem>? = null,
    private val countries: List<NamedItem>? = null,
    private val languages: List<NamedItem>? = null,
    private val facts: List<Fact>? = null,
    private val directors: List<NamedItem>? = null,
    private val actors: List<NamedItem>? = null,
    val player: List<Player> = emptyList(),
) {
    val isMovie get() = type.equals("movie", ignoreCase = true)

    fun toSAnime(): SAnime? {
        val movieId = kinopoiskId ?: id ?: return null
        val movieTitle = listOf(titleEn, titleRu, title, name).firstOrNull { !it.isNullOrBlank() } ?: return null
        return SAnime.create().apply {
            url = movieId.toString()
            title = movieTitle
            thumbnail_url = poster
            genre = genres?.mapNotNull { it.name }?.joinToString()?.takeIf { it.isNotEmpty() }
            author = directors?.mapNotNull { it.name }?.joinToString()?.takeIf { it.isNotEmpty() }
            artist = actors?.mapNotNull { it.name }?.take(5)?.joinToString()?.takeIf { it.isNotEmpty() }
            status = if (isMovie) SAnime.COMPLETED else seriesStatus()
            if (isMovie) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            description = buildDescription()
        }
    }

    private fun seriesStatus() = when (facts?.firstNotNullOfOrNull { fact -> fact.text?.takeIf { it.startsWith("Status:") }?.substringAfter(':')?.trim()?.lowercase() }) {
        "returning series", "in production" -> SAnime.ONGOING
        "ended" -> SAnime.COMPLETED
        "canceled", "cancelled" -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    private fun buildDescription() = buildString {
        if (!this@MovieItem.description.isNullOrBlank()) {
            append(this@MovieItem.description)
            append("\n\n")
        }
        ratings?.imdb?.rating?.takeIf { it > 0 }?.let { append("IMDb: ").append(it).append("/10\n") }
        year?.takeIf { it > 0 }?.let { append("Year: ").append(it).append("\n") }
        duration?.takeIf { it > 0 }?.let {
            val h = it / 60
            val m = it % 60
            append("Duration: ").append(if (h > 0) "${h}h ${m}m" else "$m min").append("\n")
        }
        languages?.mapNotNull { it.name }?.takeIf { it.isNotEmpty() }?.let {
            append("Audio: ").append(it.joinToString()).append("\n")
        }
        countries?.mapNotNull { it.name }?.takeIf { it.isNotEmpty() }?.let {
            append("Country: ").append(it.joinToString()).append("\n")
        }
    }.trim().takeIf { it.isNotEmpty() }
}

@Serializable
class Ratings(
    val imdb: Rating? = null,
)

@Serializable
class Rating(
    val rating: Double? = null,
)

@Serializable
class Fact(
    val text: String? = null,
)

@Serializable
class NamedItem(
    val name: String? = null,
)

@Serializable
class Player(
    val url: String? = null,
    val translator: String? = null,
    val source: String? = null,
    val server: Int? = null,
)

/** An entry of the embedded player's playlist: a season, an episode or a playable file. */
@Serializable
class PlaylistItem(
    val title: String? = null,
    val episode: String? = null,
    val file: String? = null,
    @SerialName("folder") private val folderEntries: List<JsonElement>? = null,
) {
    val folder get() = folderEntries?.toPlaylist()
}

/** The player pads its lists with empty arrays: keep only the entries. */
fun List<JsonElement>.toPlaylist(): List<PlaylistItem> = filterIsInstance<JsonObject>().map { it.parseAs<PlaylistItem>() }

@Serializable
class HosterData(
    val type: String,
    val key: String? = null,
    val file: String? = null,
)

/** The episode's number, or its position in the season when the player gives none. */
fun PlaylistItem.episodeKey(index: Int) = episode?.takeIf { it.isNotBlank() } ?: (index + 1).toString()
