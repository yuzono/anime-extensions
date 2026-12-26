package eu.kanade.tachiyomi.animeextension.en.lunar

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
import java.util.Locale
import java.util.TimeZone

@Serializable
class DataDto<T>(val data: T)

// ============================== Catalogue ==============================

@Serializable
class CatalogDto(val hasNextPage: Boolean = false, val items: List<AnimeDto>)

@Serializable
class CoverDto(
    private val extraLarge: String? = null,
    private val large: String? = null,
    private val medium: String? = null,
) {
    val url get() = extraLarge ?: large ?: medium
}

@Serializable
class AnimeDto(
    private val anilistId: Int? = null,
    private val titleEnglish: String? = null,
    private val titleRomaji: String? = null,
    private val alternateTitle: String? = null,
    private val coverImage: CoverDto? = null,
) {
    fun toSAnimeOrNull(): SAnime? {
        val id = anilistId ?: return null
        val name = firstTitle(titleEnglish, titleRomaji, alternateTitle) ?: return null
        return SAnime.create().apply {
            url = "/anime/$id"
            title = name
            thumbnail_url = coverImage?.url
        }
    }
}

@Serializable
class LatestDto(
    val data: List<LatestAnimeDto>,
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
class LatestAnimeDto(
    @SerialName("anilist_id") private val anilistId: Int? = null,
    private val title: String? = null,
    private val cover: String? = null,
) {
    // Entries that aren't matched to AniList have no page on the site either
    fun toSAnimeOrNull(): SAnime? {
        val id = anilistId ?: return null
        val name = firstTitle(title) ?: return null
        return SAnime.create().apply {
            url = "/anime/$id"
            title = name
            thumbnail_url = cover
        }
    }
}

// =============================== Details ===============================

@Serializable
class InfoDto(
    private val titleEnglish: String? = null,
    private val titleRomaji: String? = null,
    private val description: String? = null,
    private val coverImage: CoverDto? = null,
    private val genres: List<String>? = null,
    private val studios: List<String>? = null,
    private val status: String? = null,
    private val format: String? = null,
    private val season: String? = null,
    private val seasonYear: Int? = null,
    private val averageScore: Int? = null,
    val relations: List<AnimeDto>? = null,
    val recommendations: List<AnimeDto>? = null,
) {
    fun toSAnime(animeUrl: String) = SAnime.create().apply {
        url = animeUrl
        title = firstTitle(titleEnglish, titleRomaji)!!
        thumbnail_url = coverImage?.url
        author = studios?.joinToString()
        genre = genres?.joinToString()
        status = when (this@InfoDto.status) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            "HIATUS" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@InfoDto.description?.let { append(it.htmlToText()) }
            val facts = listOfNotNull(
                format?.let { "Format: ${it.replace('_', ' ')}" },
                season?.let { "Season: ${it.lowercase().replaceFirstChar(Char::uppercase)} ${seasonYear ?: ""}".trim() },
                averageScore?.takeIf { it > 0 }?.let { "Score: $it%" },
                titleRomaji?.takeIf { it.isNotBlank() && it != title }?.let { "Romaji: $it" },
            )
            if (facts.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(facts.joinToString("\n"))
            }
        }
    }
}

private fun firstTitle(vararg titles: String?): String? = titles.firstOrNull { !it.isNullOrBlank() }

private fun String.htmlToText(): String = Jsoup.parseBodyFragment(replace("\n", "").replace(BR_REGEX, "\n"))
    .body().wholeText().trim().replace(BLANK_LINES_REGEX, "\n\n")

private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val BLANK_LINES_REGEX = Regex("""\n{3,}""")

// =============================== Episodes ===============================

@Serializable
class EpisodeDto(
    val number: Int,
    private val title: String? = null,
    private val description: String? = null,
    private val img: String? = null,
    private val isFiller: Boolean? = null,
    private val airDate: String? = null,
    private val airDateUtc: String? = null,
    private val hasSub: Boolean? = null,
    private val hasDub: Boolean? = null,
    private val subProviders: List<ProviderDto>? = null,
    private val dubProviders: List<ProviderDto>? = null,
) {
    val audioTypes get() = listOfNotNull(TYPE_SUB.takeIf { hasSub == true }, TYPE_DUB.takeIf { hasDub == true })

    /** Server ids with the audio types they have. */
    val servers: Map<String, List<String>>
        get() = buildMap<String, MutableList<String>> {
            subProviders?.forEach { getOrPut(it.id) { mutableListOf() }.add(TYPE_SUB) }
            dubProviders?.forEach { getOrPut(it.id) { mutableListOf() }.add(TYPE_DUB) }
        }

    fun toSEpisode(animeUrl: String) = newEpisode(animeUrl, number).apply {
        this@EpisodeDto.title?.takeIf { it.isNotBlank() && !it.equals(name, ignoreCase = true) }?.let { name += " - $it" }
        date_upload = DATE_TIME_FORMAT.tryParse(airDateUtc).takeIf { it != 0L } ?: DATE_FORMAT.tryParse(airDate)
        fillermark = isFiller == true
        preview_url = img
        summary = this@EpisodeDto.description
        scanlator = audioTypes.joinToString { it.replaceFirstChar(Char::uppercase) }.ifEmpty { null }
    }
}

@Serializable
class ProviderDto(val id: String)

@Serializable
class LunarEpisodeDto(
    val episode: Int,
    @SerialName("thumbnail_url") private val thumbnailUrl: String? = null,
) {
    fun toSEpisode(animeUrl: String) = newEpisode(animeUrl, episode).apply { preview_url = thumbnailUrl }
}

private fun newEpisode(animeUrl: String, number: Int) = SEpisode.create().apply {
    url = "$animeUrl/1/$number"
    name = "Episode $number"
    episode_number = number.toFloat()
}

// The app parses episode lists of several anime at once, and SimpleDateFormat isn't thread-safe
private val DATE_TIME_FORMAT get() = utcFormat("yyyy-MM-dd'T'HH:mm:ss'Z'")
private val DATE_FORMAT get() = utcFormat("yyyy-MM-dd")

private fun utcFormat(pattern: String) = SimpleDateFormat(pattern, Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

// =============================== Streams ===============================

/** What a hoster needs to list its videos. [stream] is only set for the Lunar server. */
@Serializable
class HosterData(
    val animeId: String,
    val episode: Int,
    val server: String,
    val types: List<String>,
    val stream: LunarStreamDto? = null,
)

@Serializable
class LunarResponseDto(@SerialName("stream_data") val streamData: LunarStreamDto? = null)

@Serializable
class LunarStreamDto(
    @SerialName("m3u8_url") var m3u8Url: String,
    @SerialName("thumbnails_vtt_url") val thumbnailsVttUrl: String? = null,
    @SerialName("has_dub") val hasDub: Boolean? = null,
    val chapters: List<ChapterDto>? = null,
    val subtitles: List<LunarSubtitleDto>? = null,
)

@Serializable
class ChapterDto(
    @SerialName("start_time") private val startTime: Double,
    @SerialName("end_time") private val endTime: Double,
    private val title: String? = null,
) {
    fun toTimeStampOrNull(): TimeStamp? {
        if (endTime <= startTime) return null
        val name = title.orEmpty().ifBlank { "Chapter" }
        val lowerName = name.lowercase()
        val type = when {
            "opening" in lowerName || "intro" in lowerName || lowerName == "op" -> ChapterType.Opening
            "ending" in lowerName || "credits" in lowerName || lowerName == "ed" -> ChapterType.Ending
            "recap" in lowerName -> ChapterType.Recap
            else -> ChapterType.Other
        }
        return TimeStamp(startTime, endTime, name, type)
    }
}

@Serializable
class LunarSubtitleDto(
    private val url: String? = null,
    private val language: String? = null,
    @SerialName("language_name") private val languageName: String? = null,
    private val title: String? = null,
    private val format: String? = null,
) {
    fun toSubtitleOrNull(): Subtitle? {
        if (format?.lowercase() in IMAGE_FORMATS) return null
        // Languages the site doesn't know are named "Language (xyz)"
        val languageLabel = languageName?.takeUnless { it.isBlank() || it.startsWith("Language (") } ?: language.orEmpty()
        val label = when {
            title.isNullOrBlank() -> languageLabel
            title.contains(languageLabel, ignoreCase = true) -> title
            else -> "$languageLabel - $title"
        }
        return subtitleOrNull(url, language ?: languageLabel, label)
    }
}

@Serializable
class SourcesDto(
    val headers: Map<String, String>? = null,
    val intro: RangeDto? = null,
    val outro: RangeDto? = null,
    val sources: List<SourceDto>? = null,
    val subtitles: List<SubtitleDto>? = null,
    val thumbnails: List<ThumbnailDto>? = null,
) {
    val timestamps get() = listOfNotNull(
        intro?.toTimeStampOrNull("Opening", ChapterType.Opening),
        outro?.toTimeStampOrNull("Ending", ChapterType.Ending),
    )
}

@Serializable
class SourceDto(val url: String)

@Serializable
class ThumbnailDto(val url: String? = null)

@Serializable
class RangeDto(private val start: Double? = null, private val end: Double? = null) {
    fun toTimeStampOrNull(name: String, type: ChapterType): TimeStamp? {
        if (start == null || end == null || end <= start) return null
        return TimeStamp(start, end, name, type)
    }
}

@Serializable
class SubtitleDto(
    private val url: String? = null,
    private val lang: String? = null,
    private val label: String? = null,
) {
    fun toSubtitleOrNull() = subtitleOrNull(url, lang.orEmpty(), label.orEmpty().ifBlank { lang.orEmpty() })
}

/** Lower [rank] first: full English subtitles, then partial English ones, then other languages. */
class Subtitle(val track: Track, val rank: Int)

private fun subtitleOrNull(url: String?, language: String, label: String): Subtitle? {
    val lowerLabel = label.lowercase()
    if (url.isNullOrBlank() || "thumb" in language.lowercase() || "thumb" in lowerLabel || "episode name" in lowerLabel) return null
    val rank = when {
        !language.startsWith("en", ignoreCase = true) && "english" !in lowerLabel -> 2
        PARTIAL_SUBTITLES.any { it in lowerLabel } -> 1
        else -> 0
    }
    return Subtitle(Track(url, label.ifBlank { "Unknown" }), rank)
}

private val IMAGE_FORMATS = setOf("sup", "pgs")
private val PARTIAL_SUBTITLES = listOf("forced", "sign", "song", "dubtitle", "honorific")

const val TYPE_SUB = "sub"
const val TYPE_DUB = "dub"
