package eu.kanade.tachiyomi.animeextension.all.streamingcommunity

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.Track
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Hands the player one ready-to-read `.vtt` per subtitle track.
 *
 * VixCloud advertises subtitles in the master playlist as HLS *subtitle
 * playlists* (`/playlist/<id>?type=subtitle&rendition=<n>-<lang>&token=...`),
 * not as VTT files. Handing those straight to the player costs two sequential
 * round trips per track - fetch the playlist, then fetch the single VTT
 * segment it points at - against a token-gated CDN. A popular title carries
 * ~38 renditions, so opening one stalled the track list behind ~76 requests.
 *
 * This collapses the indirection: the stream proxy serves each track as the
 * VTT itself, and [warmUp] resolves the playlist hop and caches the bytes on a
 * small pool while the video itself is still starting. By the time the player
 * asks for a track it is normally already in memory, and anything not yet warm
 * resolves on demand.
 */
class SubtitleInterceptor : StreamInterceptor {

    private class Entry(val body: ByteArray, val cachedAt: Long)

    // Access-ordered, so the first key is the least recently used
    private val cache = LinkedHashMap<String, Entry>(16, 0.75f, true)

    // Striped, so requests for one url always share a lock without one lock per (token-signed) url
    private val locks = Array(LOCK_STRIPES) { Any() }

    override fun handles(url: HttpUrl): Boolean = url.pathSegments.firstOrNull() == "playlist" && url.queryParameter("type") == "subtitle"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET") return chain.proceed(request)

        val key = request.url.toString()
        cached(key)?.let { return vtt(request, it) }

        return synchronized(locks[Math.floorMod(key.hashCode(), LOCK_STRIPES)]) {
            cached(key)?.let { return vtt(request, it) }
            resolve(chain, request.newBuilder().removeHeader("Range").build())
        }
    }

    /**
     * Fetches the track, following the playlist hop when the upstream body is
     * an HLS subtitle playlist rather than the VTT itself. Cached on success so
     * repeated reads - the player re-reads a track when it is reselected - stay
     * local.
     */
    private fun resolve(chain: Interceptor.Chain, request: Request): Response {
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response
        val playlistUrl = response.request.url
        val fetched = response.use { it.body.bytes() }

        val body = if (fetched.isHlsPlaylist()) {
            val segment = fetched.decodeToString()
                .lineSequence()
                .map(String::trim)
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: throw IOException("Subtitle playlist listed no segment")
            val segmentUrl = playlistUrl.resolve(segment)
                ?: throw IOException("Invalid subtitle segment")
            val segmentResponse = proceedFollowingRedirects(chain, request.newBuilder().url(segmentUrl).build())
            if (!segmentResponse.isSuccessful) return segmentResponse
            segmentResponse.use { it.body.bytes() }
        } else {
            fetched
        }

        // Keep an outlier or a body that isn't WebVTT (an error page, an empty
        // answer) out of the cache rather than pinning it for the whole TTL; it
        // is still served, just re-fetched if read again.
        if (body.size <= MAX_CACHED_BYTES && body.isWebVtt()) store(request.url.toString(), body)
        return vtt(request, body)
    }

    // The source's client doesn't follow redirects, and this hop skips its redirect interceptor
    private fun proceedFollowingRedirects(chain: Interceptor.Chain, request: Request): Response {
        var current = request
        repeat(MAX_REDIRECTS) {
            val response = chain.proceed(current)
            val location = response.header("Location")
            val next = location?.let(current.url::resolve)
            if (!response.isRedirect || next == null) return response
            response.close()
            current = current.newBuilder().url(next).build()
        }
        return chain.proceed(current)
    }

    private fun cached(key: String): ByteArray? = synchronized(cache) {
        val entry = cache[key] ?: return null
        if (System.currentTimeMillis() - entry.cachedAt >= ENTRY_TTL_MS) {
            cache.remove(key)
            return null
        }
        entry.body
    }

    private fun store(key: String, body: ByteArray) = synchronized(cache) {
        cache[key] = Entry(body, System.currentTimeMillis())
        while (cache.size > MAX_ENTRIES) cache.remove(cache.keys.first())
    }

    /** Resolves [tracks] in the background, so the player finds them cached. */
    fun warmUp(client: OkHttpClient, tracks: List<Track>, headers: Headers) {
        tracks.filter { cached(it.url.toHttpUrlOrNull()?.toString() ?: it.url) == null }.forEach { track ->
            runCatching {
                warmUpPool.execute {
                    runCatching {
                        client.newCall(Request.Builder().url(track.url).headers(headers).build()).execute().close()
                    }.onFailure { Log.w(TAG, "Warm-up failed for a ${track.lang} track: $it") }
                }
            }.onFailure { Log.w(TAG, "Could not schedule warm-up: $it") }
        }
    }

    private fun vtt(request: Request, body: ByteArray): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody(VTT_TYPE))
        .build()

    private fun ByteArray.isWebVtt(): Boolean = decodeToString(0, minOf(size, 16)).trimStart('\uFEFF').startsWith(WEBVTT)

    private fun ByteArray.isHlsPlaylist(): Boolean = size >= EXTM3U.length && decodeToString(0, EXTM3U.length) == EXTM3U

    companion object {
        private const val TAG = "StreamingUnitySubs"
        private const val EXTM3U = "#EXTM3U"
        private const val WEBVTT = "WEBVTT"
        private const val MAX_REDIRECTS = 5
        private const val LOCK_STRIPES = 16
        private val VTT_TYPE = "text/vtt".toMediaType()

        /** Matches the lifetime of the signed `expires` carried by the upstream URLs. */
        private const val ENTRY_TTL_MS = 3 * 60 * 60 * 1000L
        private const val MAX_ENTRIES = 200
        private const val MAX_CACHED_BYTES = 2 * 1024 * 1024
        private const val WARM_UP_THREADS = 4

        // Shared by the four sources, so they do not each start their own threads
        private val warmUpPool by lazy {
            Executors.newFixedThreadPool(WARM_UP_THREADS) { runnable ->
                Thread(runnable, "streamingunity-subs").apply { isDaemon = true }
            }
        }
    }
}
