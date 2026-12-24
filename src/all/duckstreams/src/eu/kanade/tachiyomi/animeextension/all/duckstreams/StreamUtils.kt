package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animesource.model.Track
import java.util.Locale

internal fun parseDurationSeconds(value: String): Double? {
    value.toDoubleOrNull()?.takeIf { it > 0 }?.let { return it }

    val parts = value.split(':').mapNotNull(String::toDoubleOrNull)
    if (parts.size != value.count { it == ':' } + 1 || parts.size !in 2..3) return null
    return when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> null
    }?.takeIf { it > 0 }
}

internal fun detectResolutionLabel(text: String): String? = RESOLUTION_REGEX.findAll(text)
    .map { it.groupValues[1].lowercase(Locale.ROOT) }
    .map {
        when (it) {
            "4k", "uhd" -> "2160p"
            else -> it
        }
    }
    .minByOrNull { RESOLUTION_PRIORITY.indexOf(it) }

internal fun displayQuality(resolution: String): String = when (resolution) {
    "2160p" -> "2160p UHD"
    "1440p" -> "1440p QHD"
    "1080p" -> "1080p FHD"
    "720p" -> "720p HD"
    "480p" -> "480p SD"
    else -> resolution
}

/**
 * Extracts a stream size from the explicit `videoSize` hint or free-form labels. Decimal SI units
 * are preferred (providers usually report TB/GB/MB); binary units are accepted as a fallback.
 */
internal fun parseSizeBytes(text: String, videoSize: Long? = null): Long? {
    videoSize?.takeIf { it > 0 }?.let { return it }
    val match = SIZE_REGEX.find(text) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    val multiplier = when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "tb" -> 1_000_000_000_000.0
        "tib" -> 1_099_511_627_776.0
        "gb" -> 1_000_000_000.0
        "gib" -> 1_073_741_824.0
        "mb" -> 1_000_000.0
        "mib" -> 1_048_576.0
        "kb" -> 1_000.0
        "kib" -> 1_024.0
        else -> return null
    }
    return (value * multiplier).toLong().takeIf { it > 0 }
}

internal fun parseBitrateMbps(text: String): Double? {
    val match = BITRATE_REGEX.find(text) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    val unit = match.groupValues[2].lowercase(Locale.ROOT)
    return when {
        unit.startsWith("k") -> value / 1_000.0
        else -> value
    }.takeIf { it > 0 }
}

internal fun formatBitrateMbps(mbps: Double): String = String.format(Locale.ROOT, "%.1f Mbps", mbps)

internal fun formatReadableSize(bytes: Long): String = when {
    bytes >= 1_000_000_000_000L -> String.format(Locale.ROOT, "%.2f TB", bytes / 1_000_000_000_000.0)
    bytes >= 1_000_000_000L -> String.format(Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)
    else -> String.format(Locale.ROOT, "%.0f KB", bytes / 1_000.0)
}

/**
 * Compact subtitle availability hint appended to a stream label. Only language codes are shown in
 * the label; the full track list is selected by the host player.
 */
internal fun subtitleAvailabilityLabel(
    tracks: List<Track>,
    preferredLanguage: String,
    emoji: Boolean,
): String? {
    if (tracks.isEmpty()) return null
    val priority = languagePriority(preferredLanguage)
    val languages = tracks.mapNotNull { languageCode(it.lang) }
        .distinct()
        .sortedBy { languagePriorityRank(it, priority) }
        .take(3)
    val codeText = languages.joinToString("/") { it.uppercase(Locale.ROOT) }
    val details = listOf("${tracks.size} sub${if (tracks.size == 1) "" else "s"}", codeText.takeIf(String::isNotEmpty))
        .filterNotNull()
        .joinToString(" · ")
    return if (emoji) "💬 $details" else "◌ $details"
}

private val RESOLUTION_PRIORITY = listOf("4320p", "2160p", "1440p", "1080p", "720p", "480p")
private val RESOLUTION_REGEX = Regex(
    """(?i)(?<![a-z0-9])(4320p|2160p|4k|uhd|1440p|1080p|720p|480p)(?![a-z0-9])""",
)
private val SIZE_REGEX = Regex(
    """(?i)\b(\d+(?:\.\d+)?)\s*(TiB|TB|GiB|GB|MiB|MB|KiB|KB)\b""",
)
private val BITRATE_REGEX = Regex(
    """(?i)\b(\d+(?:\.\d+)?)\s*(Mbps|Mb/s|kbps|kb/s)\b""",
)
