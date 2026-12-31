package aniyomi.lib.mkvsync

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// The first frames can start up to 2-3 frames (125 ms) apart because of B-frames, without being out of sync
private const val MIN_SHIFT_MS = 150.0

// Block times are 16-bit: with 1 ms ticks this leaves 22 s for the length of a cluster
private const val MAX_SHIFT_MS = 10_000.0
private const val MIN_TIMESTAMP_SCALE = 1_000_000L

/** Shift of each audio track, in MKV ticks, that gives it the offset to the video it has in [hlsOffsetsMs]. */
internal fun trackShifts(hlsOffsetsMs: Map<String, Double>, mkv: MkvProbe): Map<Int, Int> {
    if (mkv.timestampScale < MIN_TIMESTAMP_SCALE) return emptyMap()
    val videoStart = mkv.tracks.firstOrNull { it.isVideo }?.let { mkv.startsMs[it.number] } ?: return emptyMap()
    val audio = mkv.tracks.filter { it.isAudio }.associateWith { audioLanguage(it.language, it.name) }
    val unknown = audio.values.count { it == null }
    return buildMap {
        for ((track, known) in audio) {
            // An omitted language element means English
            val language = known ?: "eng".takeIf { track.language == null && track.name == null && unknown == 1 && it !in audio.values }
            val expected = hlsOffsetsMs[language] ?: continue
            val start = mkv.startsMs[track.number] ?: continue
            val shiftMs = expected - (start - videoStart)
            if (abs(shiftMs) in MIN_SHIFT_MS..MAX_SHIFT_MS) {
                put(track.number, (shiftMs * 1_000_000 / mkv.timestampScale).roundToInt())
            }
        }
    }
}

/** ISO 639-2/T code of a track from its language [code], or else guessed from its [name] or [uri]. */
internal fun audioLanguage(code: String?, name: String?, uri: String = ""): String? {
    val language = code?.trim()?.lowercase()?.substringBefore('-')
    if (!language.isNullOrEmpty() && language != "und") {
        return otherCodes[language]
            ?: runCatching { Locale.forLanguageTag(language).isO3Language }.getOrNull()?.takeIf(String::isNotEmpty)
            ?: language
    }
    val hint = "${name.orEmpty()} $uri".lowercase()
    return when {
        "english" in hint -> "eng"
        "japanese" in hint || "native" in hint -> "jpn"
        else -> null
    }
}

/** ISO 639-2/B codes, which MKV files use, and a common mistake. */
private val otherCodes = mapOf(
    "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho", "cze" to "ces", "dut" to "nld",
    "fre" to "fra", "geo" to "kat", "ger" to "deu", "gre" to "ell", "ice" to "isl", "mac" to "mkd", "may" to "msa",
    "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym", "jap" to "jpn",
)
