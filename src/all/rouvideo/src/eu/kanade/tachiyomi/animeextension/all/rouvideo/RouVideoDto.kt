package eu.kanade.tachiyomi.animeextension.all.rouvideo

import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideo.Companion.resolutionDesc
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

internal object RouVideoDto {
    fun List<Video>.toAnimePage(): AnimesPage = AnimesPage(
        map { video -> video.toSAnime() },
        false,
    )

    /** A video of the `/api/v/watching` list. */
    @Serializable
    class Video(
        private val id: String,
        @SerialName("vid")
        private val code: String? = null,
        private val name: String,
        private val tags: List<String> = emptyList(),
        private val viewCount: Int = 0,
        private val likeCount: Int? = null,
        private val duration: Float = 0f, // in seconds
        private val coverImageUrl: String? = null,
        private val sources: List<Source>? = null,
    ) {
        fun toSAnime(): SAnime = SAnime.create().apply {
            val category = tags.firstOrNull()
            url = id
            title = name
            thumbnail_url = coverImageUrl
            artist = category
            author = category
            description = buildString {
                sources?.firstOrNull()?.let { append("${resolutionDesc(it.resolution.toString())}\n") }
                append("Duration: ${formatDuration(duration.toInt())}\n")
                append("View: $viewCount")
                likeCount?.let { append(" - Like: $it") }
            }
            genre = (listOfNotNull(code?.takeIf { it.isNotEmpty() }) + tags).joinToString()
            status = SAnime.COMPLETED
            initialized = true
        }
    }

    @Serializable
    class Source(
        val resolution: Int,
    )

    /** The schema.org `VideoObject` of a video page. */
    @Serializable
    class VideoObject(
        @SerialName("@type")
        val type: String? = null,
        private val name: String,
        private val description: String? = null,
        private val thumbnailUrl: List<String> = emptyList(),
        private val uploadDate: String? = null,
        private val duration: String? = null, // "PT7362S"
        @SerialName("genre")
        val tags: List<String> = emptyList(),
        private val interactionStatistic: InteractionCounter? = null,
    ) {
        fun toSAnime(id: String): SAnime = SAnime.create().apply {
            val category = tags.firstOrNull()
            url = id
            title = name
            thumbnail_url = thumbnailUrl.firstOrNull()
            artist = category
            author = category
            description = buildString {
                durationSeconds()?.let { append("Duration: ${formatDuration(it)}\n") }
                interactionStatistic?.userInteractionCount?.let { append("View: $it") }
                this@VideoObject.description
                    ?.takeIf { it.isNotBlank() && it != name }
                    ?.let { append("\n\n$it") }
            }.trim()
            genre = tags.joinToString()
            status = SAnime.COMPLETED
            initialized = true
        }

        fun toEpisode(id: String): SEpisode = SEpisode.create().apply {
            name = id
            url = id
            date_upload = uploadDate?.toDate() ?: 0L
            episode_number = 1f
        }

        private fun durationSeconds(): Int? {
            val (hours, minutes, seconds) = isoDuration.matchEntire(duration ?: return null)?.destructured ?: return null
            return (hours.toIntOrNull() ?: 0) * 3600 + (minutes.toIntOrNull() ?: 0) * 60 + (seconds.toDoubleOrNull()?.toInt() ?: 0)
        }
    }

    @Serializable
    class InteractionCounter(
        val userInteractionCount: Long? = null,
    )

    private val isoDuration = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?""")

    fun formatDuration(seconds: Int): String {
        val duration = seconds.seconds
        val hours = duration.inWholeHours
        val minutes = duration.inWholeMinutes % 60
        val remainingSeconds = duration.inWholeSeconds % 60

        return "$hours:$minutes:$remainingSeconds"
    }

    private val DATE_FORMATTER by lazy {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    private val fractionOfSecond = Regex("""(?<=:\d\d)\.\d+""")

    // Details of several videos can load at once, and SimpleDateFormat isn't thread-safe
    private fun String.toDate(): Long {
        val date = trim().replace(fractionOfSecond, "")
        return synchronized(DATE_FORMATTER) { DATE_FORMATTER.tryParse(date) }
    }
}
