package aniyomi.lib.mkvsync

import keiyoushi.source.stream.StreamInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.BufferedSource
import okio.buffer
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentSkipListSet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Fixes MKV files whose audio is out of sync because they lost the offset it has to the video, when
 * the site also has the video as HLS with the right offset. The timestamps are corrected while the
 * file is streamed or downloaded.
 *
 * An `AniSource` lists the instance in `streamInterceptors`, and calls [sync] before it returns the video.
 */
class MkvSyncInterceptor internal constructor(private val client: OkHttpClient) : StreamInterceptor {

    // A plain client: the app's has a call timeout, too short for a whole episode
    constructor() : this(OkHttpClient.Builder().connectTimeout(10.seconds).readTimeout(30.seconds).build())

    /** [shifts] are in MKV ticks by track number, [clusters] the offsets of the clusters served so far. */
    private class Stream(val shifts: Map<Int, Int>) {
        val clusters = ConcurrentSkipListSet<Long>()

        fun patch(source: BufferedSource, start: Long): BufferedSource = MkvTimestampPatchingSource(source, start, shifts) { clusters.add(it) }.buffer()
    }

    private val streams: MutableMap<String, Stream> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Stream>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stream>) = size > MAX_STREAMS
        },
    )

    private fun keyOf(url: HttpUrl) = url.host + url.encodedPath

    /**
     * Compares [mkvUrl] with [hlsOffsets] (see [HlsOffsets.probe]) and corrects it from now on if its
     * audio is off. Returns whether it is: files that are fine play directly.
     *
     * Never fails: if anything goes wrong or takes longer than [timeout], nothing changes.
     */
    suspend fun sync(
        mkvUrl: String,
        headers: Headers,
        timeout: Duration = 5.seconds,
        hlsOffsets: suspend () -> Map<String, Double>,
    ): Boolean {
        val url = mkvUrl.toHttpUrl()
        // Not a child of the caller: the timeout would wait for a blocking read in it
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            withTimeoutOrNull(timeout) {
                val offsets = scope.async { hlsOffsets() }
                val mkv = scope.async { MkvProber(client, url, headers).probe() }
                update(keyOf(url), offsets.await(), mkv.await())
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        } finally {
            scope.cancel()
        }
        return handles(url)
    }

    private fun update(key: String, hlsOffsets: Map<String, Double>, mkv: MkvProbe?) {
        if (hlsOffsets.isEmpty() || mkv == null) return
        val shifts = trackShifts(hlsOffsets, mkv)
        when {
            shifts.isEmpty() -> streams.remove(key)
            // It may be playing: keep its clusters
            shifts != streams[key]?.shifts -> streams[key] = Stream(shifts)
        }
    }

    // get() marks the stream as recently used, containsKey() does not
    override fun handles(url: HttpUrl): Boolean = streams[keyOf(url)] != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val stream = streams[keyOf(request.url)] ?: return chain.proceed(request)
        val response = client.newCall(request).execute()
        if (request.method != "GET" || (response.code != 200 && response.code != 206)) return response
        val (start, end) = if (response.code == 206) response.byteRange() ?: return response else 0L to 0L

        val source = response.body.source()
        val rewound = if (start == 0L || Ebml.startsAtSegmentChild(source)) null else rewind(request, stream, start, end)
        if (rewound != null) response.close()
        val body = (rewound ?: stream.patch(source, start)).asResponseBody(response.body.contentType(), response.body.contentLength())
        return response.newBuilder().body(body).build()
    }

    /**
     * The bytes from [start] on, read from the start of the cluster around it, or from far enough back to
     * find it. Players resume a dropped connection in the middle of a cluster, where blocks can't be told
     * apart to shift them.
     */
    private fun rewind(request: Request, stream: Stream, start: Long, end: Long): BufferedSource? {
        val from = stream.clusters.floor(start)?.takeIf { start - it <= MAX_REWIND } ?: maxOf(start - UNKNOWN_REWIND, 0L)
        var response: Response? = null
        return try {
            response = client.newCall(request.newBuilder().header("Range", "bytes=$from-$end").removeHeader("If-Range").build()).execute()
            if (response.code != 206 || response.byteRange()?.first != from) throw IOException("Range $from-$end not served")
            stream.patch(response.body.source(), from).apply { skip(start - from) }
        } catch (_: IOException) {
            // The first response is used instead, corrected from the next cluster on
            response?.close()
            null
        }
    }

    private companion object {
        const val MAX_STREAMS = 64
        const val MAX_REWIND = 16L * 1024 * 1024
        const val UNKNOWN_REWIND = 4L * 1024 * 1024
    }
}
