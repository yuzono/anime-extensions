package eu.kanade.tachiyomi.animeextension.all.castletv

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.Serializable

@Serializable
class ApiResponse<T>(
    val code: Int,
    val msg: String? = null,
    val data: T? = null,
)

// ============================== Catalogue ==============================

@Serializable
class SectionDto(
    val rows: List<RowDto> = emptyList(),
)

@Serializable
class RowDto(
    val id: Long,
    val name: String = "",
    private val type: Int? = null,
    private val contents: List<ContentDto>? = null,
) {
    // Rows also hold celebrities, which have no videos
    val titles get() = contents.orEmpty().filter { it.redirectType == REDIRECT_TITLE }

    val isBanner get() = type == ROW_BANNER

    companion object {
        private const val REDIRECT_TITLE = 1
        private const val ROW_BANNER = 4
    }
}

@Serializable
class ContentDto(
    private val title: String,
    private val coverImage: String? = null,
    val redirectType: Int? = null,
    val redirectId: Long? = null,
    val publishTime: Long = 0L,
    val heat: Long = 0L,
    val score: Double = 0.0,
    val languages: List<String> = emptyList(),
) {
    fun toSAnime() = SAnime.create().apply {
        url = redirectId!!.toString()
        title = this@ContentDto.title.trim()
        thumbnail_url = coverImage
    }
}

@Serializable
class SearchDto(
    val pages: Int = 0,
    val rows: List<MovieDto> = emptyList(),
)

// =============================== Details ===============================

@Serializable
class MovieDto(
    val id: Long,
    private val title: String,
    private val originalTitle: String? = null,
    private val score: Double? = null,
    private val movieType: Int? = null,
    private val memberLevel: Int? = null,
    private val coverHorizontalImage: String? = null,
    private val coverVerticalImage: String? = null,
    private val briefIntroduction: String? = null,
    private val languages: List<String>? = null,
    private val tags: List<String>? = null,
    private val countries: List<String>? = null,
    private val directors: List<PersonDto>? = null,
    private val actors: List<PersonDto>? = null,
    private val totalNumber: Int? = null,
    private val updateNumber: Int? = null,
    val episodes: List<EpisodeDto>? = null,
    val seasons: List<SeasonDto>? = null,
) {
    val isMovie get() = movieType == TYPE_MOVIE

    fun toSAnime() = SAnime.create().apply {
        url = id.toString()
        title = this@MovieDto.title.trim()
        thumbnail_url = coverVerticalImage ?: coverHorizontalImage
        author = directors?.joinToString { it.name }
        artist = actors?.joinToString { it.name }
        genre = tags?.joinToString { it.trim() }
        status = when {
            isMovie -> SAnime.COMPLETED
            // Equal numbers don't mean the end: airing shows often have them too
            updateNumber != null && totalNumber != null && updateNumber < totalNumber -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildList {
            briefIntroduction?.trim()?.takeIf { it.isNotEmpty() }?.let { add("$it\n") }
            when (memberLevel) {
                LEVEL_LAST_EPISODES -> add("The newest episodes are for Castle TV members, and only short previews here")
                LEVEL_ALL -> add("For Castle TV members: only short previews here")
            }
            originalTitle?.takeIf { it.isNotBlank() }?.let { add("Original title: $it") }
            score?.takeIf { it > 0 }?.let { add("Score: $it") }
            countries?.takeIf { it.isNotEmpty() }?.let { add("Country: ${it.joinToString()}") }
            languages?.takeIf { it.isNotEmpty() }?.let { add("Audio: ${it.joinToString()}") }
        }.joinToString("\n")
    }

    companion object {
        private const val TYPE_MOVIE = 2
        private const val LEVEL_LAST_EPISODES = 1
        private const val LEVEL_ALL = 2
    }
}

@Serializable
class PersonDto(
    val name: String = "",
)

@Serializable
class SeasonDto(
    val movieId: Long,
    val number: Int = 0,
)

@Serializable
class EpisodeDto(
    val id: Long,
    private val title: String? = null,
    val number: Int = 0,
    private val coverImage: String? = null,
    private val onlineTime: Long? = null,
    val videos: List<QualityDto>? = null,
    val tracks: List<TrackDto>? = null,
) {
    /** @param season the season number, or null if the anime has only one */
    fun toSEpisode(movie: MovieDto, season: Int?) = SEpisode.create().apply {
        url = "${movie.id}/${this@EpisodeDto.id}"
        name = when {
            movie.isMovie -> "Movie"
            else -> buildString {
                if (season != null) append("Season $season ")
                append("Episode $number")
                title?.trim()
                    ?.takeUnless { it.isEmpty() || it == number.toString() || it.equals("Episode $number", ignoreCase = true) }
                    ?.let { append(" - $it") }
            }
        }
        date_upload = onlineTime ?: 0L
        preview_url = coverImage
    }
}

@Serializable
class QualityDto(
    val resolution: Int,
)

@Serializable
class TrackDto(
    val languageId: Int? = null,
    private val languageName: String? = null,
    private val abbreviate: String? = null,
    val existIndividualVideo: Boolean? = null,
) {
    val name get() = languageName ?: abbreviate ?: "Unknown"
}

// =============================== Videos ================================

@Serializable
class HosterData(
    val movieId: String,
    val episodeId: String,
    val languageId: Int?,
    val resolutions: List<Int>,
)

@Serializable
class VideoRequestDto(
    private val clientType: String,
    private val androidVersion: String,
    private val apkSignKey: String,
    private val packageName: String,
    private val movieId: String,
    private val episodeId: String,
    private val languageId: String?,
    private val resolution: String,
)

@Serializable
class VideoDto(
    val videoUrl: String? = null,
    val isPreview: Boolean? = null,
    val permissionDenied: Boolean? = null,
    val videos: List<QualityDto>? = null,
    private val subtitles: List<SubtitleDto>? = null,
) {
    val subtitleTracks get() = subtitles.orEmpty().mapNotNull { it.toTrack() }
}

@Serializable
class SubtitleDto(
    private val title: String? = null,
    private val abbreviate: String? = null,
    private val url: String? = null,
    private val isAI: Int? = null,
) {
    fun toTrack(): Track? {
        if (url.isNullOrBlank()) return null
        val language = title ?: abbreviate ?: "Unknown"
        return Track(url, if (isAI == 1) "$language (AI)" else language)
    }
}
