package eu.kanade.tachiyomi.animeextension.en.animex

import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import java.text.SimpleDateFormat

// ============================== Requests ==============================

@Serializable
class CatalogVariables(
    private val filter: CatalogFilterDto,
    private val sort: List<SortDto>,
    private val limit: Int,
    private val offset: Int,
)

@Serializable
class CatalogFilterDto(
    private val query: String? = null,
    private val statusIn: List<String>? = null,
    private val seasonIn: List<String>? = null,
    private val seasonYearMin: Int? = null,
    private val seasonYearMax: Int? = null,
    private val formatIn: List<String>? = null,
    private val genres: List<String>? = null,
    private val excludedGenres: List<String>? = null,
    private val subDubFilter: String? = null,
)

@Serializable
class SortDto(
    private val field: String,
    private val direction: String,
)

@Serializable
class AnimeVariables(
    private val id: String? = null,
    private val anilistId: Int? = null,
)

// =============================== Catalog ==============================

@Serializable
class CatalogDto(val catalogAnime: CatalogPageDto)

@Serializable
class CatalogPageDto(
    private val items: List<AnimeDto>,
    private val hasNextPage: Boolean = false,
) {
    fun toAnimesPage() = AnimesPage(items.filter { it.hasTitle }.map { it.toSAnimeEntry() }, hasNextPage)
}

/** The episodes that aired last, so a title can be listed more than once. */
@Serializable
class RecentDto(
    private val results: List<AnimeDto>,
    private val hasNextPage: Boolean = false,
) {
    fun toAnimesPage() = AnimesPage(results.filter { it.hasTitle && it.isAdult != true }.map { it.toSAnimeEntry() }.distinctBy { it.url }, hasNextPage)
}

@Serializable
class CoverDto(
    private val extraLarge: String? = null,
    private val large: String? = null,
    private val medium: String? = null,
) {
    val url get() = extraLarge ?: large ?: medium
}

// =============================== Details ==============================

@Serializable
class AnimeResponse(val anime: AnimeDto? = null)

@Serializable
class AnimeDto(
    private val id: String,
    private val anilistId: Int,
    private val titleEnglish: String? = null,
    private val titleRomaji: String? = null,
    private val coverImage: CoverDto? = null,
    private val bannerImage: String? = null,
    private val description: String? = null,
    private val synonyms: List<String>? = null,
    private val status: String? = null,
    private val format: String? = null,
    private val genres: List<String>? = null,
    private val studios: List<String>? = null,
    private val averageScore: Int? = null,
    private val season: String? = null,
    private val seasonYear: Int? = null,
    private val episodeCount: Int? = null,
    private val duration: Int? = null,
    val isAdult: Boolean? = null,
    val relations: List<LinkedAnimeDto>? = null,
    val recommendations: List<LinkedAnimeDto>? = null,
) {
    val hasTitle get() = titleOf(titleEnglish, titleRomaji) != null

    fun toSAnimeEntry() = SAnime.create().apply {
        url = "$id|$anilistId"
        title = titleOf(titleEnglish, titleRomaji)!!
        thumbnail_url = coverImage?.url
    }

    fun toSAnime(knownUrl: String? = null) = toSAnimeEntry().apply {
        knownUrl?.let { url = it }
        background_url = bannerImage
        author = studios?.joinToString()?.ifEmpty { null }
        genre = genres?.joinToString()?.ifEmpty { null }
        status = when (this@AnimeDto.status) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            "HIATUS" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@AnimeDto.description?.let { append(htmlToText(it), "\n\n") }
            format?.let { append("Format: ", it.toLabel(), "\n") }
            listOfNotNull(season?.toLabel(), seasonYear).joinToString(" ").ifEmpty { null }?.let { append("Season: ", it, "\n") }
            episodeCount?.let { append("Episodes: ", it, "\n") }
            duration?.let { append("Duration: ", it, " min\n") }
            averageScore?.takeIf { it > 0 }?.let { append("Score: ", it, "/100\n") }
            val otherTitles = (listOfNotNull(titleRomaji) + synonyms.orEmpty()).filter { it.isNotBlank() && it != title }.distinct()
            if (otherTitles.isNotEmpty()) append("\nOther titles:\n", otherTitles.joinToString("\n") { "- $it" })
        }.trim().ifEmpty { null }
    }
}

@Serializable
class LinkedAnimeDto(
    val animeId: String? = null,
    val anilistId: Int? = null,
    val titleEnglish: String? = null,
    val titleRomaji: String? = null,
    val coverImage: CoverDto? = null,
    val isAdult: Boolean? = null,
)

/** Titles that the site itself doesn't have come without an id. */
fun List<LinkedAnimeDto>?.toSAnimeList(): List<SAnime> = orEmpty()
    .filter { it.animeId != null && it.anilistId != null && it.isAdult != true && titleOf(it.titleEnglish, it.titleRomaji) != null }
    .map {
        SAnime.create().apply {
            url = "${it.animeId}|${it.anilistId}"
            title = titleOf(it.titleEnglish, it.titleRomaji)!!
            thumbnail_url = it.coverImage?.url
        }
    }
    .distinctBy { it.url }

private fun titleOf(english: String?, romaji: String?) = english?.ifBlank { null } ?: romaji?.ifBlank { null }

private fun String.toLabel() = if (length <= 3) this else split('_').joinToString(" ") { if (it == "TV") it else it.lowercase().replaceFirstChar(Char::uppercase) }

private val LINE_BREAK_REGEX = Regex("""\s*<br\s*/?>\s*""", RegexOption.IGNORE_CASE)
private val BLANK_LINES_REGEX = Regex("""\n{3,}""")

private fun htmlToText(html: String) = Jsoup.parseBodyFragment(html.replace(LINE_BREAK_REGEX, "\n"))
    .body().wholeText().replace(BLANK_LINES_REGEX, "\n\n").trim()

// ============================== Episodes ==============================

@Serializable
class EpisodeDto(
    private val number: Float,
    private val titles: TitlesDto? = null,
    private val description: String? = null,
    private val img: String? = null,
    private val airDateUtc: String? = null,
    private val isFiller: Boolean? = null,
    private val hasSub: Boolean? = null,
    private val hasDub: Boolean? = null,
) {
    @Serializable
    class TitlesDto(
        val en: String? = null,
        @SerialName("x-jat") val romaji: String? = null,
    )

    val isAvailable get() = hasSub == true || hasDub == true

    fun toSEpisode(animeUrl: String, dateFormat: SimpleDateFormat) = SEpisode.create().apply {
        val label = number.toString().removeSuffix(".0")
        url = "$animeUrl|$label"
        episode_number = number
        name = "Episode $label".let { base ->
            val title = titles?.run { en?.ifBlank { null } ?: romaji?.ifBlank { null } }
            if (title == null || title == base) base else "$base: $title"
        }
        date_upload = dateFormat.tryParse(airDateUtc)
        scanlator = listOfNotNull("Sub".takeIf { hasSub == true }, "Dub".takeIf { hasDub == true }).joinToString()
        fillermark = isFiller == true
        summary = description?.trim()?.ifEmpty { null }
        preview_url = img
    }
}

// =============================== Videos ===============================

@Serializable
class ServersDto(
    val subProviders: List<ProviderDto> = emptyList(),
    val dubProviders: List<ProviderDto> = emptyList(),
)

@Serializable
class ProviderDto(val id: String)

@Serializable
class SourcesDto(
    val sources: List<SourceDto> = emptyList(),
    private val tracks: List<TrackDto>? = null,
    private val chapters: List<ChapterDto>? = null,
    val headers: HeadersDto? = null,
) {
    // The seek previews are listed as captions without a label
    val thumbnailsUrl get() = tracks?.firstOrNull { it.isThumbnails }?.url

    val subtitles get() = tracks.orEmpty()
        .filterNot { it.isThumbnails }
        .map { Track(it.url, it.label?.ifBlank { null } ?: it.lang?.ifBlank { null } ?: "Unknown") }
        .distinctBy { it.url }

    val timestamps get() = chapters.orEmpty().filter { it.end > it.start }.map {
        val type = when (it.title) {
            "Intro" -> ChapterType.Opening
            "Outro" -> ChapterType.Ending
            else -> ChapterType.Other
        }
        TimeStamp(it.start, it.end, it.title, type)
    }
}

@Serializable
class SourceDto(val url: String)

@Serializable
class TrackDto(
    val url: String,
    val label: String? = null,
    val lang: String? = null,
) {
    val isThumbnails get() = url.substringBefore('?').endsWith("/thumbnails.vtt")
}

@Serializable
class ChapterDto(
    val title: String,
    val start: Double,
    val end: Double,
)

@Serializable
class HeadersDto(
    @SerialName("Referer") val referer: String? = null,
    @SerialName("Origin") val origin: String? = null,
)

// ============================== Vidcloud ==============================

@Serializable
class VidcloudKeysDto(
    val epoch: Long,
    val time: Long,
    val publicKey: String,
    val challenge: String,
)

@Serializable
class VidcloudResponse(
    @SerialName("p") val players: List<VidcloudPlayerDto> = emptyList(),
)

@Serializable
class VidcloudPlayerDto(
    @SerialName("source") val sources: List<VidcloudSourceDto> = emptyList(),
    private val tracks: List<VidcloudTrackDto>? = null,
    @SerialName("intro_start_ms") private val introStart: Long? = null,
    @SerialName("intro_end_ms") private val introEnd: Long? = null,
    @SerialName("outro_start_ms") private val outroStart: Long? = null,
    @SerialName("outro_end_ms") private val outroEnd: Long? = null,
) {
    // The seek previews are listed as a "chapter" track
    val thumbnailsUrl get() = tracks?.firstOrNull { it.label == "chapter" }?.vttUrl

    val subtitles get() = tracks.orEmpty().filter { it.label != "chapter" }.mapNotNull { track ->
        val url = track.url?.ifEmpty { null } ?: track.vttUrl?.ifEmpty { null } ?: return@mapNotNull null
        Track(url, track.label)
    }

    val timestamps get() = listOfNotNull(
        timestamp(introStart, introEnd, "Intro", ChapterType.Opening),
        timestamp(outroStart, outroEnd, "Outro", ChapterType.Ending),
    )

    private fun timestamp(start: Long?, end: Long?, name: String, type: ChapterType): TimeStamp? {
        if (start == null || end == null || end <= start) return null
        return TimeStamp(start / 1000.0, end / 1000.0, name, type)
    }
}

@Serializable
class VidcloudSourceDto(
    val src: String,
    private val label: String? = null,
) {
    val hasDub get() = label != "sub"
}

@Serializable
class VidcloudTrackDto(
    val label: String,
    val url: String? = null,
    @SerialName("vtt_url") val vttUrl: String? = null,
)
