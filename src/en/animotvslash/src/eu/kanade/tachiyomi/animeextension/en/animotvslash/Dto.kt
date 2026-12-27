package eu.kanade.tachiyomi.animeextension.en.animotvslash

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.Serializable

/** A quality of the site's MP4 player. */
@Serializable
class SourceDto(val src: String, val label: String? = null)

/** An episode of player.animotv.ru. */
@Serializable
class PlayerDto(
    private val master: String,
    private val alt: List<String> = emptyList(),
    private val subs: List<SubtitleDto> = emptyList(),
    private val skip: String? = null,
) {
    /** The same video on several hosts. */
    val streams get() = (listOf(master) + alt).filter(String::isNotEmpty).distinct()

    val tracks get() = subs.map { it.toTrack() }

    /** From "op=01:52-03:20;ed=22:05-23:33". */
    val timestamps: List<TimeStamp>
        get() {
            val ranges = skip.orEmpty().split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
            return skipTimestamps(ranges["op"], ranges["ed"])
        }
}

@Serializable
class SubtitleDto(
    private val url: String,
    private val label: String? = null,
    private val lang: String? = null,
    private val language: String? = null,
) {
    fun toTrack() = Track(url, label ?: language ?: lang ?: "English")
}

@Serializable
class StreamsDto(val sources: List<StreamDto> = emptyList())

@Serializable
class StreamDto(
    val name: String,
    val url: String,
    private val type: String,
    private val subtitles: List<SubtitleDto> = emptyList(),
    private val intro: RangeDto? = null,
    private val outro: RangeDto? = null,
) {
    val isHls get() = type == "hls"

    val tracks get() = subtitles.map { it.toTrack() }

    val timestamps
        get() = listOfNotNull(
            intro?.let { opening(it.start, it.end) },
            outro?.let { ending(it.start, it.end) },
        )
}

@Serializable
class RangeDto(val start: Double, val end: Double)

/** From the players' "01:52-03:20" ranges. */
internal fun skipTimestamps(opening: String?, ending: String?): List<TimeStamp> = listOfNotNull(
    opening?.toRange()?.let { (start, end) -> opening(start, end) },
    ending?.toRange()?.let { (start, end) -> ending(start, end) },
)

private fun opening(start: Double, end: Double) = TimeStamp(start, end, "Opening", ChapterType.Opening).takeIf { end > start }

private fun ending(start: Double, end: Double) = TimeStamp(start, end, "Ending", ChapterType.Ending).takeIf { end > start }

private fun String.toRange(): Pair<Double, Double>? {
    val times = split('-').map { time ->
        time.trim().split(':').fold(0.0) { total, part -> total * 60 + (part.toDoubleOrNull() ?: return null) }
    }
    return if (times.size == 2) times[0] to times[1] else null
}
