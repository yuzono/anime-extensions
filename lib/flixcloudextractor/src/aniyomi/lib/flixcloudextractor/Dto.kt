package aniyomi.lib.flixcloudextractor

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// ============================= Embed page =============================

@Serializable
internal class EmbedData(
    private val subtitles: List<Subtitle>? = null,
    @SerialName("intro_chapter") private val introChapter: Chapter? = null,
    @SerialName("outro_chapter") private val outroChapter: Chapter? = null,
    @SerialName("thumbnails_vtt") val thumbnailsVtt: String? = null,
    /** Index of the audio track the player starts with, from the embed url's `a` parameter. */
    @SerialName("default_audio_track") val defaultAudioTrack: Int? = null,
) {
    /** @param defaultsFirst lists the subtitles the player turns on before the others. */
    fun subtitleTracks(defaultsFirst: Boolean): List<Track> = subtitles.orEmpty()
        .filter { it.url.startsWith("https://") }
        .let { list -> if (defaultsFirst) list.sortedByDescending { it.default == true } else list }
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

// ============================= enc-dec.app ============================

@Serializable
internal class TokenRequest(private val data: JsonObject)

@Serializable
internal class StreamRequest(private val data: Data) {
    @Serializable
    class Data(
        private val context: JsonObject,
        @SerialName("stream_response") private val streamResponse: JsonObject,
    )
}

@Serializable
internal class DecResponse<T>(
    private val status: Int,
    private val result: T? = null,
) {
    fun resultOrNull(): T? = result.takeIf { status == 200 }
}

@Serializable
internal class TokenResult(
    val token: String = "",
    val context: JsonObject = JsonObject(emptyMap()),
)

@Serializable
internal class StreamResult(
    val stream: String = "",
    val context: JsonObject = JsonObject(emptyMap()),
)
