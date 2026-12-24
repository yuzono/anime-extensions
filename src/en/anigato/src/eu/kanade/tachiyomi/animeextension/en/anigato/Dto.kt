package eu.kanade.tachiyomi.animeextension.en.anigato

import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
class CatalogResponseDto(
    private val media: List<AnimeMediaDto> = emptyList(),
    private val hasNextPage: Boolean = false,
) {
    fun toAnimesPage(titlePref: String) = AnimesPage(media.map { it.toSAnime(titlePref) }, hasNextPage)
}

@Serializable
class AnimeMediaDto(
    val id: Int,
    val title: TitleDto? = null,
    val coverImage: CoverImageDto? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val format: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val genres: List<String>? = null,
    val studios: StudiosDto? = null,
    private val nextAiringEpisode: NextAiringEpisodeDto? = null,
) {
    /** The site's episode list also has the next episode, and those of titles that aren't out yet. */
    fun hasAired(episode: EpisodeDto): Boolean {
        if (status?.uppercase() == "NOT_YET_RELEASED") return false
        val next = nextAiringEpisode ?: return true
        return if (next.isUpcoming()) episode.number < next.episode else episode.number <= next.episode
    }

    fun toSAnime(titlePref: String): SAnime = SAnime.create().apply {
        url = "/watch/$id"
        title = this@AnimeMediaDto.title?.pick(titlePref).orEmpty()
        thumbnail_url = coverImage?.extraLarge
            ?: coverImage?.large
            ?: coverImage?.medium
            ?: bannerImage
        description = this@AnimeMediaDto.description?.let {
            Jsoup.parseBodyFragment(it).body().wholeText().replace("\r", "").replace(BLANK_LINES_REGEX, "\n\n").trim()
        }
        genre = genres?.joinToString()
        author = studios?.nodes?.mapNotNull { it.name?.takeIf(String::isNotBlank) }?.joinToString()
        status = when (this@AnimeMediaDto.status?.uppercase()) {
            "RELEASING" -> SAnime.ONGOING
            "HIATUS" -> SAnime.ON_HIATUS
            "FINISHED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        fetch_type = FetchType.Episodes
    }
}

@Serializable
class NextAiringEpisodeDto(
    val episode: Int,
    private val airingAt: Long,
) {
    fun isUpcoming(): Boolean = airingAt * 1000 > System.currentTimeMillis()
}

@Serializable
class TitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
    val userPreferred: String? = null,
) {
    fun pick(pref: String): String = when (pref) {
        "romaji" -> romaji ?: english ?: userPreferred ?: native ?: ""
        "native" -> native ?: romaji ?: english ?: userPreferred ?: ""
        else -> english ?: romaji ?: userPreferred ?: native ?: ""
    }
}

@Serializable
class CoverImageDto(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
)

@Serializable
class StudiosDto(
    val nodes: List<StudioNodeDto>? = null,
)

@Serializable
class StudioNodeDto(
    val name: String? = null,
)

@Serializable
class EpisodesResponseDto(
    val episodes: List<EpisodeDto>? = null,
)

@Serializable
class EpisodeDto(
    val number: Float,
    private val title: String? = null,
    private val airDate: String? = null,
) {
    fun toSEpisode(animeId: String): SEpisode = SEpisode.create().apply {
        val label = number.toString().removeSuffix(".0")
        val episodeTitle = title?.trim().orEmpty()
        url = "/watch/$animeId/$label"
        name = if (episodeTitle.isEmpty() || episodeTitle.equals("Episode $label", ignoreCase = true)) {
            "Episode $label"
        } else {
            "Episode $label: $episodeTitle"
        }
        episode_number = number
        date_upload = parseIsoDate(airDate)
    }
}

@Serializable
class WatchResponseDto(
    val streams: List<StreamDto>? = null,
    val loadingMore: Boolean? = null,
) {
    /** Later responses mostly add servers, but can also lack one an [earlier] response had. */
    fun withMissingFrom(earlier: WatchResponseDto): WatchResponseDto {
        val current = streams.orEmpty()
        val names = current.map { it.displayName }
        return WatchResponseDto(current + earlier.streams.orEmpty().filter { it.displayName !in names }, loadingMore)
    }
}

@Serializable
class StreamDto(
    private val serverName: String? = null,
    private val name: String? = null,
    val url: String? = null,
    val subtitles: List<SubtitleDto>? = null,
) {
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: serverName?.takeIf { it.isNotBlank() }
            ?: "Server"
}

@Serializable
class SubtitleDto(
    val url: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val machine: Boolean? = null,
) {
    /** Labels can be bare file names, so the language is added for the player to pick a track by. */
    fun trackName(): String {
        val name = label?.takeIf { it.isNotBlank() }
        val code = lang?.takeIf { it.isNotBlank() } ?: return name ?: "Subtitle"
        val locale = Locale.forLanguageTag(code)
        // Some servers give a name instead of a code, which comes back in lower case
        val language = locale.getDisplayLanguage(Locale.ENGLISH).takeUnless { it.isEmpty() || it.equals(code, ignoreCase = true) } ?: code
        val nativeLanguage = locale.getDisplayLanguage(locale).ifEmpty { language }
        return when {
            name == null -> language
            name.contains(language, ignoreCase = true) || name.contains(nativeLanguage, ignoreCase = true) -> name
            else -> "$language - $name"
        }
    }
}

@Serializable
class WatchErrorDto(
    val message: String? = null,
)

@Serializable
class HosterStreamData(
    val displayName: String = "",
    val audio: String = "",
    val url: String = "",
    val subtitles: List<SubtitleDto> = emptyList(),
)

@Serializable
class HosterData(
    val streams: List<HosterStreamData> = emptyList(),
)

private val BLANK_LINES_REGEX = Regex("""\n\s*\n""")

internal val ISO_DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
}

internal fun parseIsoDate(raw: String?): Long = ISO_DATE_FORMAT.get()?.tryParse(raw) ?: 0L
