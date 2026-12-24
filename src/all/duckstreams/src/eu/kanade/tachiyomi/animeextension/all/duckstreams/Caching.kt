package eu.kanade.tachiyomi.animeextension.all.duckstreams

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl

/**
 * Small thread-safe, access-ordered TTL cache used for Stremio addon responses. Keeping it local
 * to the source (instead of relying only on OkHttp's HTTP cache) avoids re-parsing large catalog,
 * stream, and subtitle payloads that providers often serve with short or no cache headers.
 */
internal class TtlCache<K, V>(
    private val ttlMillis: Long,
    private val maxEntries: Int = 128,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry<V>(val value: V, val expiresAt: Long)

    private val entries = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean = size > maxEntries
    }

    @Synchronized
    fun get(key: K): V? {
        val entry = entries[key] ?: return null
        if (entry.expiresAt <= clock()) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: K, value: V, ttlMillis: Long = this.ttlMillis) {
        if (ttlMillis <= 0L) {
            entries.remove(key)
            return
        }
        entries[key] = Entry(value, clock() + ttlMillis)
    }

    @Synchronized
    fun remove(key: K): V? = entries.remove(key)?.value

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }
}

/**
 * Tracks explicit cache-clear generations so the first successful fetch of each non-stream URL
 * after session cache invalidation bypasses OkHttp's disk cache with [CacheControl.FORCE_NETWORK],
 * while keeping normal HTTP caching active for catalog, metadata, manifest, and subtitle requests.
 */
internal class SessionHttpCacheController(
    private val maxTrackedUrls: Int = 256,
) {
    private var epoch: Long = 0L
    private val refreshedInEpoch = LinkedHashSet<String>()

    @Synchronized
    fun invalidateAll() {
        epoch++
        refreshedInEpoch.clear()
    }

    @Synchronized
    fun currentEpoch(): Long = epoch

    @Synchronized
    fun cacheControlFor(urlKey: String, defaultCacheControl: CacheControl? = null): CacheControl? {
        if (epoch == 0L || urlKey in refreshedInEpoch) {
            return defaultCacheControl
        }
        return CacheControl.FORCE_NETWORK
    }

    @Synchronized
    fun markRefreshed(urlKey: String, requestEpoch: Long) {
        if (requestEpoch <= 0L || epoch != requestEpoch || urlKey in refreshedInEpoch) return
        if (refreshedInEpoch.size >= maxTrackedUrls) {
            refreshedInEpoch.remove(refreshedInEpoch.first())
        }
        refreshedInEpoch.add(urlKey)
    }
}

internal data class StreamEvaluationSummary(
    val unplayableCount: Int,
    val unplayablePreviews: List<String>,
    val hasPlayableStreams: Boolean,
)

internal fun summarizeUnplayableStream(stream: StreamDto): String? {
    val parts = buildList {
        stream.name?.let(::sanitizeDiagnosticText)?.takeIf(String::isNotEmpty)?.let(::add)
        val detail = stream.title ?: stream.description
        detail?.let(::sanitizeDiagnosticText)
            ?.takeIf { text -> text.isNotEmpty() && none { it.equals(text, ignoreCase = true) } }
            ?.let(::add)
    }
    return parts.joinToString(" - ").takeIf(String::isNotEmpty)?.take(80)
}

internal fun summarizeRawStreams(streams: List<StreamDto>): StreamEvaluationSummary {
    if (streams.isEmpty()) {
        return StreamEvaluationSummary(
            unplayableCount = 0,
            unplayablePreviews = emptyList(),
            hasPlayableStreams = false,
        )
    }
    var unplayableCount = 0
    val previews = ArrayList<String>(2)
    for (stream in streams) {
        if (stream.toPlayableStreamUrl() == null) {
            unplayableCount++
            if (previews.size < 2) {
                summarizeUnplayableStream(stream)?.let { preview ->
                    if (preview !in previews) previews += preview
                }
            }
        }
    }
    return StreamEvaluationSummary(
        unplayableCount = unplayableCount,
        unplayablePreviews = previews,
        hasPlayableStreams = unplayableCount < streams.size,
    )
}

/**
 * Fetches stream JSON with [CacheControl.FORCE_NETWORK] so stale OkHttp disk entries (including
 * `CacheControlInterceptor`-widened `max-age=600` responses) never hide newly available streams,
 * while caching valid playable responses in [streamCache] and immediately discarding empty or
 * informational-only responses so retries hit the provider cleanly.
 */
internal suspend fun fetchAndCacheStreams(
    streamCache: TtlCache<String, List<StreamDto>>,
    cacheKey: String,
    fetchStreamsJson: suspend (CacheControl) -> String,
    parseStreams: (String) -> List<StreamDto>,
    commitCache: (() -> Unit) -> Unit = { write -> write() },
): List<StreamDto> {
    streamCache.get(cacheKey)?.let { cached ->
        if (summarizeRawStreams(cached).hasPlayableStreams) {
            return cached
        }
        streamCache.remove(cacheKey)
    }

    val responseText = fetchStreamsJson(CacheControl.FORCE_NETWORK)
    val streams = parseStreams(responseText)
    val hasPlayable = summarizeRawStreams(streams).hasPlayableStreams
    commitCache {
        if (hasPlayable) {
            streamCache.put(cacheKey, streams)
        } else {
            streamCache.remove(cacheKey)
        }
    }
    return streams
}

internal fun buildNoVerifiedStreamsMessage(
    media: MediaUrl,
    expected: ExpectedEpisode,
    rawCount: Int,
    rawSummary: StreamEvaluationSummary,
    stats: StreamFilterStats,
): String {
    if (!rawSummary.hasPlayableStreams && rawSummary.unplayableCount > 0) {
        val count = rawSummary.unplayableCount
        val noun = if (count == 1) "entry" else "entries"
        val previewSuffix = rawSummary.unplayablePreviews
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" | ", prefix = ": [", postfix = "]")
            .orEmpty()
        return "The stream addon returned $count informational/unplayable $noun without a playable " +
            "URL or infoHash for ${media.describeIdentity()} (${expected.describe()})$previewSuffix. " +
            "Retry in a moment if streams are still caching."
    }

    return "No verified streams for ${media.describeIdentity()} " +
        "(${expected.describe()}). Refusing to play a different episode. raw=$rawCount " +
        "unplayable=${rawSummary.unplayableCount} http=${stats.httpCount} " +
        "http-episode-mismatch=${stats.httpMismatchDropped} http-explicit-mismatch=${stats.httpExplicitMismatchDropped} " +
        "http-unconfirmed=${stats.httpUnconfirmedDropped} " +
        "http-dropped-pref=${stats.httpHiddenDropped} resolution-dropped=${stats.resolutionDropped} " +
        "p2p-kept=${stats.p2pKept} p2p-dropped=${stats.p2pDropped} " +
        "p2p-explicit-mismatch=${stats.p2pExplicitMismatchDropped}"
}

/** Runs [block] over [items] with at most [limit] concurrent coroutines, preserving input order. */
internal suspend fun <T, R> List<T>.mapBounded(limit: Int, block: suspend (T) -> R): List<R> = coroutineScope {
    val semaphore = Semaphore(limit.coerceAtLeast(1))
    map { item ->
        async {
            semaphore.withPermit { block(item) }
        }
    }.awaitAll()
}
