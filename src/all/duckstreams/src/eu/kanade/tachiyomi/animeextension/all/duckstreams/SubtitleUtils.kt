package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonResource
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.ManifestDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.ResourceDto
import eu.kanade.tachiyomi.animesource.model.Track
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

internal const val OPEN_SUBTITLES_V3_MANIFEST = "https://opensubtitles-v3.strem.io/manifest.json"

internal val openSubtitlesV3Addon: AddonDto = AddonDto(
    transportUrl = OPEN_SUBTITLES_V3_MANIFEST,
    manifest = ManifestDto(
        name = "OpenSubtitles v3",
        types = listOf("movie", "series"),
        resources = listOf(ResourceDto(name = AddonResource.SUBTITLES)),
        idPrefixes = listOf("tt"),
    ),
)

internal fun normalizeImdbId(raw: String?): String? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val candidate = value.substringBefore(':').lowercase(Locale.ROOT)
    return candidate.takeIf { IMDB_ID_REGEX.matches(it) }
}

internal fun subtitleRequestIds(media: MediaUrl, imdbId: String?, episodeNumber: Float? = null): List<String> {
    val ids = LinkedHashSet<String>()
    media.streamId.takeIf(String::isNotBlank)?.let(ids::add)

    val imdb = normalizeImdbId(imdbId) ?: normalizeImdbId(media.baseId) ?: normalizeImdbId(media.videoId)
    if (imdb != null) {
        when (media.type) {
            "movie" -> ids.add(imdb)
            "series" -> {
                if (media.season != null && media.episode != null) {
                    ids.add("$imdb:${media.season}:${media.episode}")
                }
                // OpenSubtitles indexes long-running anime (One Piece, Naruto, ...) by absolute
                // episode number under season 1, even when the metadata uses TVDB seasons.
                absoluteAnimeEpisode(media, episodeNumber)?.let { ids.add("$imdb:1:$it") }
            }
        }
    }
    return ids.toList()
}

internal fun absoluteAnimeEpisode(media: MediaUrl, episodeNumber: Float? = null): Int? = expectedEpisode(media, episodeNumber).absolute

internal data class ReleaseSubtitleExtras(
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
) {
    fun normalizedOrNull(): ReleaseSubtitleExtras? {
        val normalized = ReleaseSubtitleExtras(
            filename = filename?.trim()?.takeIf(String::isNotEmpty),
            videoHash = videoHash?.trim()?.takeIf(String::isNotEmpty),
            videoSize = videoSize?.takeIf { it > 0 },
        )
        return normalized.takeIf { !it.isEmpty }
    }

    val isEmpty: Boolean
        get() = filename.isNullOrBlank() &&
            videoHash.isNullOrBlank() &&
            (videoSize == null || videoSize <= 0)

    fun cacheKey(): String = listOf(
        filename.orEmpty(),
        videoHash.orEmpty(),
        videoSize?.toString().orEmpty(),
    ).joinToString("|")

    fun toPathExtras(): String? = normalizedOrNull()?.let { extras ->
        buildList {
            extras.filename?.let { add("filename=${encodeSubtitleExtraValue(it)}") }
            extras.videoHash?.let { add("videoHash=${encodeSubtitleExtraValue(it)}") }
            extras.videoSize?.let { add("videoSize=$it") }
        }.joinToString("&").takeIf(String::isNotEmpty)
    }
}

/**
 * Season packs and batches do not identify a single video file, so sending their names as the
 * `filename` extra makes subtitle addons match the wrong release (or none at all). Keep hash/size
 * extras for those streams and only send a filename when it names one episode.
 */
internal fun StreamDto.releaseSubtitleExtras(): ReleaseSubtitleExtras? {
    val hints = behaviorHints
    val isSeasonPack = streamData?.parsedFile?.seasonPack == true
    val torrentTitle = streamData?.torrent?.title?.takeUnless { isSeasonPack || it.looksLikePackLabel() }
    val filename = sequenceOf(hints?.filename, streamData?.filename, torrentTitle)
        .mapNotNull { it?.trim() }
        .firstOrNull {
            it.isNotEmpty() && !it.looksLikePackLabel() && (!isSeasonPack || it.hasExplicitSingleEpisode())
        }

    return ReleaseSubtitleExtras(
        filename = filename,
        videoHash = hints?.videoHash,
        videoSize = hints?.videoSize,
    ).normalizedOrNull()
}

internal fun subtitleBaseDirectory(url: HttpUrl): HttpUrl = if (url.encodedPath.endsWith("/")) {
    url
} else {
    url.newBuilder().addPathSegment("").build()
}

internal fun subtitleRequestUrl(
    addonBaseUrl: HttpUrl,
    mediaType: String,
    requestId: String,
    extras: ReleaseSubtitleExtras? = null,
): HttpUrl {
    val builder = addonBaseUrl.newBuilder()
        .addPathSegment("subtitles")
        .addPathSegment(mediaType)
    val pathExtras = extras?.toPathExtras()
    if (pathExtras.isNullOrEmpty()) {
        return builder.addPathSegment("$requestId.json").build()
    }
    return builder
        .addPathSegment(requestId)
        .addEncodedPathSegment("$pathExtras.json")
        .build()
}

internal fun resolveSubtitleUrl(baseUrl: HttpUrl, rawUrl: String?): HttpUrl? {
    val value = rawUrl?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val resolved = value.toHttpUrlOrNull() ?: baseUrl.resolve(value) ?: return null
    return resolved.takeIf { it.scheme == "https" || it.scheme == "http" }
}

internal fun subtitleTracks(result: SubtitleResultDto, baseUrl: HttpUrl): List<Track> = subtitleTracks(result.subtitles, baseUrl)

internal fun subtitleTracks(
    subtitles: List<SubtitleResultDto.SubtitleDto>?,
    baseUrl: HttpUrl,
): List<Track> = subtitles.orEmpty().mapNotNull { subtitle ->
    val url = resolveSubtitleUrl(baseUrl, subtitle.url) ?: return@mapNotNull null
    val baseLabel = sequenceOf(subtitle.lang, subtitle.language, subtitle.label)
        .mapNotNull { it?.trim() }
        .firstOrNull(String::isNotEmpty)
        ?: "Unknown"
    val flags = buildList {
        if (subtitle.forced == true) add("Forced")
        if (subtitle.hearingImpaired == true) add("SDH")
    }
    val label = if (flags.isEmpty()) baseLabel else "$baseLabel [${flags.joinToString(", ")}]"
    Track(url.toString(), label)
}

internal fun mergeSubtitleTracks(
    perStreamTracks: List<Track>,
    fallbackTracks: List<Track>,
    language: String,
): List<Track> = finalizeSubtitleTracks(perStreamTracks + fallbackTracks, language)

internal fun finalizeSubtitleTracks(tracks: List<Track>, language: String): List<Track> {
    val priority = languagePriority(language)
    val seen = HashSet<Pair<String, String>>()
    return tracks.filter { track ->
        val url = track.url.trimEnd('/')
        val languageKey = languageCode(track.lang) ?: track.lang.lowercase(Locale.ROOT)
        seen.add(url to languageKey)
    }.sortedBy { track -> languagePriorityRank(track.lang, priority) }
}

private fun encodeSubtitleExtraValue(value: String): String = encodeUriValue(value)

private val IMDB_ID_REGEX = Regex("^tt\\d+$", RegexOption.IGNORE_CASE)
