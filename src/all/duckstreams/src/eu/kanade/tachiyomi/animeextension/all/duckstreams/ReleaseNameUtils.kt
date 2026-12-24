package eu.kanade.tachiyomi.animeextension.all.duckstreams

/**
 * Shared release-name checks used by episode matching and subtitle extras. Keeping one definition
 * prevents the subtitle and stream paths from disagreeing about what counts as a batch/season pack.
 */
internal fun String.looksLikePackLabel(): Boolean {
    val label = withoutReleaseYearRanges()
    return PACK_BATCH_MARKER.containsMatchIn(label) ||
        PACK_SEASON_ONLY.containsMatchIn(label) ||
        hasEpisodeRange(label)
}

/** True for a single explicit `SxxEyy` episode label (and not an episode range). */
internal fun String.hasExplicitSingleEpisode(): Boolean = EXPLICIT_EPISODE_LABEL.containsMatchIn(this) &&
    !hasEpisodeRange(withoutReleaseYearRanges())

private fun hasEpisodeRange(label: String): Boolean = PACK_EPISODE_RANGE.findAll(label).any { match ->
    val isPlainNumericPair = match.value.first().isDigit()
    val isSeasonDashSingleEpisode = isPlainNumericPair &&
        SEASON_DASH_EPISODE_SEPARATOR.matches(match.value) &&
        SEASON_PREFIX_BEFORE_NUMBER.containsMatchIn(label.substring(0, match.range.first)) &&
        !TRAILING_RANGE_CONTINUATION.containsMatchIn(label.substring(match.range.last + 1))
    !isSeasonDashSingleEpisode
}

internal fun isPackReleaseFilename(name: String): Boolean = name.looksLikePackLabel()

/** Year spans such as `2020-2024` are metadata, not episode ranges. */
internal fun String.withoutReleaseYearRanges(): String = RELEASE_YEAR_RANGE.replace(this, " ")

private val RELEASE_YEAR_RANGE = Regex("(?i)\\b(?:19|20)\\d{2}\\s*[-~]\\s*(?:19|20)\\d{2}\\b")
private val SEASON_DASH_EPISODE_SEPARATOR = Regex("\\d+\\s+-\\s+\\d+")
private val SEASON_PREFIX_BEFORE_NUMBER = Regex("(?i)\\bseason\\s+$")
private val TRAILING_RANGE_CONTINUATION = Regex("^\\s*[-~]\\s*\\d")
private val PACK_BATCH_MARKER = Regex("(?i)\\b(?:batch|complete|season\\s*pack|full\\s*season)\\b")
private val PACK_SEASON_ONLY = Regex(
    "(?i)\\bS\\d{1,2}\\b" +
        "(?![\\s._-]*(?:e|ep|episode)[\\s._-]*\\d)" +
        "(?![\\s._-]*\\d{1,4}(?=\\z|[^\\w]|v\\d))",
)
private val EXPLICIT_EPISODE_LABEL = Regex("(?i)(?<![a-z0-9])S0*\\d{1,2}[\\s._-]*E0*\\d{1,4}(?!\\d)")
private val PACK_EPISODE_RANGE = Regex(
    "(?i)E0*\\d{1,4}\\s*[-~]\\s*(?:S0*\\d{1,2}[\\s._-]*)?E?0*\\d{1,4}(?![0-9a-z])|\\b\\d{1,4}\\s*[-~]\\s*\\d{1,4}\\b",
)
