package eu.kanade.tachiyomi.animeextension.ru.aniliberty

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
class Release(
    val id: Int,
    val name: Names? = null,
    val year: Int? = null,
    val type: ValueRef? = null,
    val season: ValueRef? = null,
    val poster: Poster? = null,
    val description: String? = null,
    val genres: List<Genre> = emptyList(),
    @SerialName("is_ongoing") val isOngoing: Boolean? = null,
    @SerialName("is_in_production") val isInProduction: Boolean? = null,
    @SerialName("episodes_total") val episodesTotal: Int? = null,
    val episodes: List<Episode> = emptyList(),
)

@Serializable
class Names(
    val main: String? = null,
    val english: String? = null,
)

@Serializable
class ValueRef(val value: String? = null)

@Serializable
class Genre(val name: String? = null)

@Serializable
class Poster(
    val src: String? = null,
    val optimized: PosterSrc? = null,
)

@Serializable
class PosterSrc(val src: String? = null)

@Serializable
class Episode(
    val id: String,
    val name: String? = null,
    val ordinal: Float? = null,
    val opening: Timecode? = null,
    val ending: Timecode? = null,
    val duration: Int? = null,
    @SerialName("hls_1080") val hls1080: String? = null,
    @SerialName("hls_720") val hls720: String? = null,
    @SerialName("hls_480") val hls480: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
)

@Serializable
class Timecode(
    val start: Double? = null,
    val stop: Double? = null,
)

@Serializable
class CatalogResponse(
    val data: List<Release> = emptyList(),
    val meta: Meta? = null,
)

@Serializable
class Meta(val pagination: Pagination? = null)

@Serializable
class Pagination(
    @SerialName("current_page") val currentPage: Int = 1,
    @SerialName("total_pages") val totalPages: Int = 1,
)

@Serializable
class Franchise(
    @SerialName("franchise_releases") val franchiseReleases: List<FranchiseRelease> = emptyList(),
)

@Serializable
class FranchiseRelease(
    @SerialName("sort_order") val sortOrder: Int? = null,
    val release: Release? = null,
)

internal class AnimeFields(
    val id: String,
    val title: String,
    val posterUrl: String?,
    val genre: String?,
    val status: Int,
    val description: String?,
)

internal fun Release.mappedFieldsOrNull(baseUrl: String): AnimeFields? {
    val title = name?.main?.takeIf { it.isNotBlank() }
        ?: name?.english?.takeIf { it.isNotBlank() }
        ?: return null
    return AnimeFields(
        id = id.toString(),
        title = title,
        posterUrl = poster?.bestSrc().resolveAssetUrl(baseUrl),
        genre = genres.mapNotNull { it.name }.joinToString().ifBlank { null },
        status = when {
            isOngoing == true -> SAnime.ONGOING
            isInProduction == true -> SAnime.ONGOING
            isOngoing == false && isInProduction == false && episodesTotal != null && episodesTotal > 0 -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        },
        description = buildString {
            this@mappedFieldsOrNull.year?.let { append("Год: $it\n") }
            this@mappedFieldsOrNull.type?.value?.let { append("Тип: $it\n") }
            this@mappedFieldsOrNull.season?.value?.let { append("Сезон: $it\n") }
            this@mappedFieldsOrNull.episodesTotal?.let { append("Эпизодов: $it\n") }
            if (isNotEmpty()) append('\n')
            append(this@mappedFieldsOrNull.description?.trim().orEmpty())
        }.trim().ifBlank { null },
    )
}

internal fun Release.mappedFields(baseUrl: String): AnimeFields = mappedFieldsOrNull(baseUrl)
    ?: throw Exception("AniLiberty release $id has no title")

private fun AnimeFields.toSAnime(): SAnime = SAnime.create().apply {
    url = this@toSAnime.id
    title = this@toSAnime.title
    thumbnail_url = this@toSAnime.posterUrl
    genre = this@toSAnime.genre
    status = this@toSAnime.status
    description = this@toSAnime.description
}

fun Release.toSAnimeOrNull(baseUrl: String): SAnime? = mappedFieldsOrNull(baseUrl)?.toSAnime()

fun Release.toSAnime(baseUrl: String): SAnime = mappedFields(baseUrl).toSAnime()

internal class EpisodeFields(
    val url: String,
    val name: String,
    val number: Float,
    val dateUpload: Long,
)

internal fun Release.mappedEpisodes(): List<EpisodeFields> {
    val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return episodes.map { episode ->
        EpisodeFields(
            url = "$id|${episode.id}",
            name = episode.displayName(type?.value),
            number = episode.ordinal ?: 0f,
            dateUpload = dateFormat.tryParse(episode.publishedAt),
        )
    }.sortedByDescending { it.number }
}

fun Release.toEpisodes(): List<SEpisode> = mappedEpisodes().map { fields ->
    SEpisode.create().apply {
        url = fields.url
        name = fields.name
        episode_number = fields.number
        date_upload = fields.dateUpload
    }
}

fun Episode.toVideos(headers: Headers): List<Video> {
    val timestamps = buildList {
        opening?.toTimeStamp("Opening", ChapterType.Opening, duration)?.let(::add)
        ending?.toTimeStamp("Ending", ChapterType.Ending, duration)?.let(::add)
    }
    return listOfNotNull(
        hls1080.toVideo("1080p", 1080, headers, timestamps),
        hls720.toVideo("720p", 720, headers, timestamps),
        hls480.toVideo("480p", 480, headers, timestamps),
    )
}

private val ALLOWED_HOST_SUFFIXES = listOf("aniliberty.top", "anilibria.app", "libria.fun")

private fun String.isAllowedUrl(): Boolean {
    val url = toHttpUrlOrNull() ?: return false
    return url.scheme == "https" && ALLOWED_HOST_SUFFIXES.any { suffix ->
        url.host == suffix || url.host.endsWith(".$suffix")
    }
}

private fun String?.resolveAssetUrl(baseUrl: String): String? {
    val value = this?.takeIf { it.isNotBlank() } ?: return null
    val absolute = when {
        value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true) -> value
        else -> baseUrl.trimEnd('/') + if (value.startsWith("/")) value else "/$value"
    }
    return absolute.takeIf { it.isAllowedUrl() }
}

internal fun String?.toVideo(title: String, resolution: Int, headers: Headers, timestamps: List<TimeStamp>): Video? = this?.takeIf { it.isAllowedUrl() }?.let {
    Video(
        videoUrl = it,
        videoTitle = title,
        resolution = resolution,
        headers = headers,
        timestamps = timestamps,
    )
}

internal fun Timecode.toTimeStamp(name: String, type: ChapterType, duration: Int?): TimeStamp? {
    val from = start ?: return null
    val to = stop ?: return null
    val end = duration?.takeIf { it > 0 }?.let { minOf(to, it.toDouble()) } ?: to
    if (end <= from) return null
    return TimeStamp(start = from, end = end, name = name, type = type)
}

internal fun Episode.displayName(releaseType: String?): String {
    val base = if (releaseType == "MOVIE") {
        "Фильм"
    } else {
        "Серия ${ordinal?.toString()?.removeSuffix(".0") ?: ""}".trim()
    }
    return name?.takeIf { it.isNotBlank() }?.let { "$base. $it" } ?: base
}

internal fun Poster.bestSrc(): String? = optimized?.src?.takeIf { it.isNotBlank() } ?: src
