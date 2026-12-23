package eu.kanade.tachiyomi.animeextension.es.mhdflix

import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
class SearchRequest(
    val query: String,
    val page: Int,
    val limit: Int,
    val type: String? = null,
    val genre: String? = null,
    val year: Int? = null,
)

@Serializable
class DataResponse<T>(val data: T)

@Serializable
class ListResponse<T>(
    val status: Int = 200,
    val message: String? = null,
    val totalPage: Int = 1,
    val data: List<T> = emptyList(),
)

@Serializable
class MediaDto(
    val idMedia: Int,
    private val title: String,
    private val type: String,
    @SerialName("poster_path") private val posterPath: String? = null,
    @SerialName("backdrop_path") private val backdropPath: String? = null,
    @SerialName("release_date") private val releaseDate: String? = null,
    private val content: String? = null,
    private val runtime: Int? = null,
    private val vote: Float? = null,
    private val genders: List<String> = emptyList(),
) {
    fun toSAnime() = SAnime.create().apply {
        setMedia(type, idMedia, this@MediaDto.title, posterPath)
    }

    fun toMovieEpisodes() = listOf(
        SEpisode.create().apply {
            url = "$TYPE_MOVIE/$idMedia"
            name = "Película"
            episode_number = 1F
            date_upload = DATE_FORMAT.tryParse(releaseDate)
        },
    )

    fun toSAnimeDetails() = toSAnime().apply {
        background_url = backdropPath?.toImageUrl("w1280")
        genre = genders.joinToString().takeIf(String::isNotEmpty)
        description = buildString {
            content?.trim()?.let(::append)
            val extra = listOfNotNull(
                releaseDate?.take(4)?.takeIf(String::isNotEmpty)?.let { "Año: $it" },
                runtime?.takeIf { it > 0 }?.let { "Duración: $it min" },
                vote?.takeIf { it > 0 }?.let { "Puntuación: ${it.toString().removeSuffix(".0")}/10" },
            )
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        if (type == TYPE_MOVIE) {
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }
}

@Serializable
class SimilarsDto(val similars: List<SimilarDto>)

@Serializable
class SimilarDto(
    private val id: Int,
    private val title: String,
    private val type: String,
    private val poster: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        setMedia(type, id, this@SimilarDto.title, poster)
    }
}

@Serializable
class LatestEpisodeDto(
    val idSerie: Int,
    private val title: String,
    @SerialName("poster_path") private val stillPath: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        setMedia(TYPE_SERIES, idSerie, this@LatestEpisodeDto.title, stillPath)
    }
}

@Serializable
class SeasonDto(
    @SerialName("idSeasson") val id: Int,
    val num: Int = 1,
)

@Serializable
class EpisodeDto(
    @SerialName("idEpisodios") private val id: Int,
    @SerialName("numEpisode") val number: Float,
    private val title: String? = null,
    private val overview: String? = null,
    @SerialName("air_date") private val airDate: String? = null,
    @SerialName("poster_path") private val stillPath: String? = null,
) {
    fun toSEpisode(season: Int, position: Int) = SEpisode.create().apply {
        url = "episode/$id"
        name = buildString {
            append("T", season, "x", number.toString().removeSuffix(".0"))
            title?.trim()?.takeIf(String::isNotEmpty)?.let { append(" - ", it) }
        }
        episode_number = position.toFloat()
        date_upload = DATE_FORMAT.tryParse(airDate)
        summary = overview?.trim()?.takeIf(String::isNotEmpty)
        preview_url = stillPath?.toImageUrl("w300")
    }
}

@Serializable
class LinkDto(
    val link: String? = null,
    val language: NameDto? = null,
    val quality: NameDto? = null,
)

@Serializable
class NameDto(val name: String? = null)

const val TYPE_MOVIE = "movie"
const val TYPE_SERIES = "tv"

private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

private fun SAnime.setMedia(type: String, id: Int, name: String, poster: String?) {
    url = "$type/$id"
    title = name.trim()
    thumbnail_url = poster?.toImageUrl("w500")
}

private fun String.toImageUrl(size: String): String? = when {
    isEmpty() -> null
    startsWith("http") -> this
    else -> "https://image.tmdb.org/t/p/$size$this"
}
