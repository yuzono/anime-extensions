package eu.kanade.tachiyomi.animeextension.tr.tranimeci

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

@Serializable
class AnimeDto(
    private val id: String,
    private val title: String,
    private val image: String? = null,
) {
    fun toSAnime(baseUrl: String) = SAnime.create().apply {
        url = animePath(id)
        title = this@AnimeDto.title
        thumbnail_url = image?.let { absoluteUrl(baseUrl, it) }
    }
}

@Serializable
class PaginationDto(
    private val page: Int,
    private val totalPages: Int,
) {
    val hasNextPage get() = page < totalPages
}

@Serializable
class CatalogFiltersDto(
    val genres: List<GenreDto>,
    val studios: List<StudioDto>,
    val currentYear: Int,
)

@Serializable
class GenreDto(
    val name: String,
    val slug: String,
)

@Serializable
class StudioDto(
    val name: String,
)

@Serializable
class DetailsDto(
    private val slug: String,
    private val title: String,
    private val titleEnglish: String? = null,
    private val japaneseTitle: String? = null,
    private val description: String? = null,
    private val poster: String? = null,
    private val rating: Float? = null,
    private val year: Int? = null,
    private val status: String? = null,
    private val genres: List<String> = emptyList(),
    private val studio: String? = null,
    private val director: String? = null,
    private val episodes: List<EpisodeDto> = emptyList(),
) {
    fun toSAnime(baseUrl: String) = SAnime.create().apply {
        url = animePath(slug)
        title = this@DetailsDto.title
        thumbnail_url = poster?.let { absoluteUrl(baseUrl, it) }
        genre = genres.joinToString().takeIf(String::isNotEmpty)
        author = studio
        artist = director
        status = when (this@DetailsDto.status) {
            "Devam Ediyor" -> SAnime.ONGOING
            "Tamamlandı" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@DetailsDto.description?.let { append(it.trim(), "\n\n") }
            rating?.takeIf { it > 0 }?.let { append("Puan: ", it, "\n") }
            year?.let { append("Yıl: ", it, "\n") }
            listOfNotNull(titleEnglish, japaneseTitle)
                .filter { it.isNotBlank() && it != this@DetailsDto.title }
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.let { append("Alternatif isimler: ", it.joinToString()) }
        }.trim()
    }

    fun toEpisodeList(): List<SEpisode> = episodes
        .sortedByDescending { it.number }
        .map { it.toSEpisode() }
}

@Serializable
class EpisodeDto(
    val number: Float,
    private val displayLabel: String? = null,
    private val seasonNumber: Int? = null,
    private val href: String,
    private val releaseDate: String? = null,
) {
    fun toSEpisode() = SEpisode.create().apply {
        url = href
        name = buildString {
            seasonNumber?.let { append("Sezon ", it, " ") }
            append("Bölüm ", displayLabel ?: number.toString().removeSuffix(".0"))
        }
        episode_number = number
        date_upload = synchronized(dateFormat) { dateFormat.tryParse(releaseDate) }
    }
}

/** The player's data on an episode page. Its sources come from the API, which needs [sourcesNonce]. */
@Serializable
class PlayerDto(
    val id: String,
    val slug: String,
    val sourcesNonce: String,
    val activeEpisode: ActiveEpisodeDto,
)

@Serializable
class EpisodeDataDto(
    val activeEpisode: ActiveEpisodeDto,
)

@Serializable
class ActiveEpisodeDto(
    private val number: Float,
    val locked: Boolean = false,
    val videoSources: List<VideoSourceDto> = emptyList(),
    val subtitleSources: List<SubtitleDto> = emptyList(),
) {
    val numberText get() = number.toString().removeSuffix(".0")
}

@Serializable
class VideoSourceDto(
    val quality: String,
    val urls: List<String> = emptyList(),
)

@Serializable
class SubtitleDto(
    val label: String,
    val url: String,
)

/**
 * The site moved from `/series/<slug>` to `/anime/<slug>` and redirects the old paths. Entries keep the old
 * path so they still match the ones already in users' libraries.
 */
fun animePath(slug: String) = "/series/$slug"

private fun absoluteUrl(baseUrl: String, url: String) = if (url.startsWith("/")) baseUrl + url else url
