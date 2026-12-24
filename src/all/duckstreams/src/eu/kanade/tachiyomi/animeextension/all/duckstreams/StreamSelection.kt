package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

internal data class StreamCandidate(
    val video: Video,
    val infoHash: String?,
    val resolution: Int,
    val bitrateMbps: Double?,
    val sizeBytes: Long?,
    val isTorrent: Boolean,
    val episodeMatch: Boolean,
    val httpEpisodeAccepted: Boolean,
    val episodeMismatch: Boolean = false,
    val fileIdx: Int?,
    val languageKey: String,
    val attachedSubtitleTracks: List<Track>,
    val releaseExtras: ReleaseSubtitleExtras?,
)

internal data class StreamFilterOptions(
    val includeHttpStreams: Boolean,
    val minResolution: Int,
    val showUnverifiedTorrents: Boolean,
    val isMovie: Boolean,
)

internal data class StreamFilterStats(
    val httpCount: Int = 0,
    val httpMismatchDropped: Int = 0,
    val httpUnconfirmedDropped: Int = 0,
    val httpHiddenDropped: Int = 0,
    val resolutionDropped: Int = 0,
    val p2pKept: Int = 0,
    val p2pDropped: Int = 0,
    val httpExplicitMismatchDropped: Int = 0,
    val p2pExplicitMismatchDropped: Int = 0,
)

internal data class FilteredStreamCandidates(
    val candidates: List<StreamCandidate>,
    val stats: StreamFilterStats,
)

/**
 * Applies the user's stream visibility rules. HTTP streams are preferred but still checked for
 * resolution and explicit episode mismatches; torrents require an episode match unless the user
 * opted into unverified torrents. Unknown (0) resolutions are never dropped by the minimum filter.
 */
internal fun filterStreamCandidates(
    candidates: List<StreamCandidate?>,
    options: StreamFilterOptions,
): FilteredStreamCandidates {
    var httpCount = 0
    var httpMismatchDropped = 0
    var httpUnconfirmedDropped = 0
    var httpHiddenDropped = 0
    var resolutionDropped = 0
    var p2pKept = 0
    var p2pDropped = 0
    var httpExplicitMismatchDropped = 0
    var p2pExplicitMismatchDropped = 0
    val kept = ArrayList<StreamCandidate>(candidates.size)

    for (candidate in candidates) {
        if (candidate == null) continue
        val tooLowResolution = options.minResolution > 0 &&
            candidate.resolution in 1 until options.minResolution
        when {
            !candidate.isTorrent && !options.includeHttpStreams -> {
                httpHiddenDropped++
            }
            !candidate.isTorrent && tooLowResolution -> {
                resolutionDropped++
            }
            !candidate.isTorrent && candidate.episodeMismatch -> {
                httpMismatchDropped++
                httpExplicitMismatchDropped++
            }
            !candidate.isTorrent && (!options.isMovie && !candidate.httpEpisodeAccepted) -> {
                httpMismatchDropped++
                httpUnconfirmedDropped++
            }
            !candidate.isTorrent -> {
                httpCount++
                kept += candidate
            }
            tooLowResolution -> {
                resolutionDropped++
            }
            candidate.episodeMismatch -> {
                // Explicitly labelled wrong episodes are never eligible, even with the unverified toggle.
                p2pDropped++
                p2pExplicitMismatchDropped++
            }
            candidate.episodeMatch || options.showUnverifiedTorrents -> {
                p2pKept++
                kept += candidate
            }
            else -> {
                p2pDropped++
            }
        }
    }

    return FilteredStreamCandidates(
        candidates = kept,
        stats = StreamFilterStats(
            httpCount = httpCount,
            httpMismatchDropped = httpMismatchDropped,
            httpUnconfirmedDropped = httpUnconfirmedDropped,
            httpHiddenDropped = httpHiddenDropped,
            resolutionDropped = resolutionDropped,
            p2pKept = p2pKept,
            p2pDropped = p2pDropped,
            httpExplicitMismatchDropped = httpExplicitMismatchDropped,
            p2pExplicitMismatchDropped = p2pExplicitMismatchDropped,
        ),
    )
}

private fun normalizeStreamUrlKey(url: String): String {
    val parsed = url.toHttpUrlOrNull() ?: return url.substringBefore(':').lowercase(Locale.ROOT) + ":" + url.substringAfter(':', "")
    return buildString {
        append(parsed.scheme.lowercase(Locale.ROOT))
        append("://")
        append(parsed.host.lowercase(Locale.ROOT))
        val defaultPort = (parsed.scheme.equals("https", true) && parsed.port == 443) ||
            (parsed.scheme.equals("http", true) && parsed.port == 80)
        if (!defaultPort) {
            append(':')
            append(parsed.port)
        }
        append(parsed.encodedPath)
        parsed.encodedQuery?.let {
            append('?')
            append(it)
        }
        parsed.encodedFragment?.let {
            append('#')
            append(it)
        }
    }
}

internal fun dedupeStreamCandidates(candidates: List<StreamCandidate>): List<StreamCandidate> = candidates
    .groupBy {
        listOf(
            normalizeStreamUrlKey(it.video.videoUrl),
            it.infoHash?.lowercase(Locale.ROOT).orEmpty(),
            it.fileIdx?.toString().orEmpty(),
            it.resolution.toString(),
            it.languageKey,
        )
    }
    .values
    .map { duplicates ->
        val best = duplicates.maxWithOrNull(
            compareBy<StreamCandidate> { it.bitrateMbps ?: 0.0 }
                .thenBy { it.sizeBytes ?: 0L }
                .thenBy { it.attachedSubtitleTracks.size }
                .thenBy { if (it.releaseExtras != null) 1 else 0 },
        )!!
        val mergedSubtitles = duplicates
            .flatMap { it.attachedSubtitleTracks }
            .distinctBy { it.url.trimEnd('/') to (languageCode(it.lang) ?: it.lang.lowercase(Locale.ROOT)) }
        if (mergedSubtitles.size == best.attachedSubtitleTracks.size) {
            best
        } else {
            best.copy(attachedSubtitleTracks = mergedSubtitles)
        }
    }

internal fun sortStreamCandidates(candidates: List<StreamCandidate>): List<StreamCandidate> = candidates.sortedWith(
    compareBy<StreamCandidate> {
        when {
            !it.isTorrent -> 0
            it.episodeMatch -> 1
            else -> 2
        }
    }
        .thenByDescending { it.video.preferred }
        .thenByDescending { it.resolution }
        .thenByDescending { it.bitrateMbps ?: 0.0 }
        .thenByDescending { it.sizeBytes ?: 0L },
)

internal fun selectStreamCandidates(
    candidates: List<StreamCandidate>,
    maxStreams: Int,
): List<StreamCandidate> = sortStreamCandidates(dedupeStreamCandidates(candidates))
    .take(maxStreams.coerceAtLeast(0))
