package eu.kanade.tachiyomi.animeextension.all.duckstreams

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

internal data class MediaUrl(
    val type: String,
    val metadataType: String,
    val baseId: String,
    val season: Int? = null,
    val episode: Int? = null,
    val videoId: String? = null,
    /** Provider-verified series-absolute episode number, never inferred from display numbering. */
    val absoluteEpisode: Int? = null,
) {
    val streamId: String
        get() = videoId?.takeIf(String::isNotBlank) ?: if (type == "series" && season != null && episode != null) {
            "$baseId:$season:$episode"
        } else {
            baseId
        }
}

internal val MetaDto.resolvedImdbId: String?
    get() = imdbId?.trim()?.takeIf(String::isNotEmpty) ?: imdbIdSnake?.trim()?.takeIf(String::isNotEmpty)

internal fun normalizeCatalogMediaType(type: String): String? = when (type.lowercase(Locale.ROOT)) {
    "movie", "anime.movie" -> "movie"
    "series", "anime", "anime.series" -> "series"
    else -> null
}

internal fun mediaUrl(identity: MediaUrl): String = buildString {
    append(identity.type)
    append('|')
    append(identity.metadataType)
    append('|')
    append(identity.baseId)
    when {
        identity.episode != null && identity.season != null -> {
            append("|e:")
            append(identity.season)
            append(':')
            append(identity.episode)
        }
        identity.season != null -> {
            append("|s:")
            append(identity.season)
        }
    }
    identity.videoId?.let {
        append("|v:")
        append(it)
    }
    identity.absoluteEpisode?.takeIf { it > 0 }?.let {
        append("|a:")
        append(it)
    }
}

internal fun episodeMediaUrl(
    media: MediaUrl,
    season: Int,
    episode: Int,
    videoId: String? = null,
    absoluteEpisode: Int? = null,
): String = mediaUrl(
    media.copy(
        season = season,
        episode = episode,
        videoId = videoId,
        absoluteEpisode = absoluteEpisode?.takeIf { it > 0 },
    ),
)

internal fun parseMediaUrl(raw: String): MediaUrl? {
    val parts = raw.split('|')
    // Legacy two-part URLs (`type|id` or `type|id:season:episode`) from earlier releases. Keep
    // parsing them so saved library entries and episode URLs migrate without breaking.
    if (parts.size == 2) {
        val type = normalizeCatalogMediaType(parts[0]) ?: return null
        val match = LEGACY_EPISODE_ID.matchEntire(parts[1])
        return if (match == null) {
            MediaUrl(type, parts[0], parts[1])
        } else {
            MediaUrl(
                type = type,
                metadataType = parts[0],
                baseId = match.groupValues[1],
                season = match.groupValues[2].toIntOrNull(),
                episode = match.groupValues[3].toIntOrNull(),
            )
        }
    }
    if (parts.size !in 3..6) return null

    val type = normalizeCatalogMediaType(parts[0]) ?: return null
    val metadataType = parts[1].takeIf(String::isNotBlank) ?: return null
    val baseId = parts[2].takeIf(String::isNotBlank) ?: return null
    if (parts.size == 3) return MediaUrl(type, metadataType, baseId)

    val suffix = parts.drop(3)
    val episodeSuffixIndex = suffix.indexOfFirst { EPISODE_PART.matches(it) }
    val seasonSuffixIndex = suffix.indexOfFirst { SEASON_PART.matches(it) }
    val coordinateIndex = when {
        episodeSuffixIndex >= 0 -> 3 + episodeSuffixIndex
        seasonSuffixIndex >= 0 -> 3 + seasonSuffixIndex
        else -> return null
    }
    val videoId = parts.drop(coordinateIndex + 1).firstNotNullOfOrNull { VIDEO_ID_PART.matchEntire(it)?.groupValues?.get(1) }
    val absoluteEpisode = parts.drop(coordinateIndex + 1)
        .firstNotNullOfOrNull { ABSOLUTE_PART.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { n -> n > 0 } }
    val coordinatePart = parts[coordinateIndex]
    val seasonMatch = SEASON_PART.matchEntire(coordinatePart)
    if (seasonMatch != null) {
        val season = seasonMatch.groupValues[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return MediaUrl(type, metadataType, baseId, season = season, videoId = videoId, absoluteEpisode = absoluteEpisode)
    }

    val episodeMatch = EPISODE_PART.matchEntire(coordinatePart) ?: return null
    val season = episodeMatch.groupValues[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    val episode = episodeMatch.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
    return MediaUrl(type, metadataType, baseId, season, episode, videoId, absoluteEpisode)
}

internal fun formatImdbRating(rating: JsonElement?): String? {
    val value = (rating as? JsonPrimitive)?.contentOrNull?.trim()?.toDoubleOrNull() ?: return null
    if (!value.isFinite() || value !in 0.0..10.0) return null
    return String.format(Locale.ROOT, "IMDb: %.1f/10", value)
}

internal fun metadataDescription(
    description: String?,
    releaseInfo: String?,
    imdbRating: JsonElement?,
): String? = listOfNotNull(
    description?.trim()?.takeIf(String::isNotEmpty),
    releaseInfo?.trim()?.takeIf(String::isNotEmpty)?.let { "Release: $it" },
    formatImdbRating(imdbRating),
).distinct().joinToString("\n\n").takeIf(String::isNotEmpty)

private val LEGACY_EPISODE_ID = Regex("^(.+):(\\d+):(\\d+)$")
private val SEASON_PART = Regex("s:(\\d+)")
private val EPISODE_PART = Regex("e:(\\d+):(\\d+)")
private val VIDEO_ID_PART = Regex("^v:(.+)$")
private val ABSOLUTE_PART = Regex("^a:(\\d+)$")
