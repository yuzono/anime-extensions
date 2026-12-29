package aniyomi.lib.flixcloudextractor

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class EmbedData(
    private val subtitles: List<Subtitle>? = null,
    @SerialName("intro_chapter") private val introChapter: Chapter? = null,
    @SerialName("outro_chapter") private val outroChapter: Chapter? = null,
    @SerialName("thumbnails_vtt") val thumbnailsVtt: String? = null,
    /** Index of the audio track the player starts with, from the embed url's `a` parameter. */
    @SerialName("default_audio_track") val defaultAudioTrack: Int? = null,
) {
    /** The subtitles, starting with the ones the player turns on. */
    fun subtitleTracks(): List<Track> = subtitles.orEmpty()
        .filter { it.url.startsWith("https://") }
        .sortedByDescending { it.default == true }
        .map { Track(it.url, it.language ?: "Unknown") }

    fun timestamps(): List<TimeStamp> = listOfNotNull(
        introChapter?.toTimeStamp("Intro", ChapterType.Opening),
        outroChapter?.toTimeStamp("Outro", ChapterType.Ending),
    )
}

@Serializable
internal class Subtitle(
    val url: String,
    val language: String? = null,
    val default: Boolean? = null,
)

@Serializable
internal class Chapter(
    private val start: Long? = null,
    private val end: Long? = null,
) {
    fun toTimeStamp(name: String, type: ChapterType): TimeStamp? {
        return TimeStamp(start?.toDouble() ?: return null, end?.toDouble() ?: return null, name, type)
    }
}
