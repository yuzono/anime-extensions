package eu.kanade.tachiyomi.animeextension.en.reanime

import android.util.Log
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Plays flixcloud streams: playlists are XOR-encrypted, and segments may be images whose payload is
 * XOR-encrypted.
 *
 * Handles the streams given to [register] and every url listed in a playlist it served, so segments
 * and variant playlists are decrypted whichever host they are on, while other requests to
 * flixcloud (embed page, api) are left alone.
 */
class FlixStreamInterceptor(private val sourceHeaders: () -> Headers) : StreamInterceptor {

    private class Stream(val mask: ByteArray, val playlistKey: ByteArray)

    /** Each stream's state, keyed by the directory of its urls. */
    private val streams: MutableMap<String, Stream> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Stream>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stream>) = size > MAX_STREAMS
        },
    )

    // Dedicated client: 30s timeout, larger connection pool. DO NOT force HTTP/1.1 (causes 403s)
    private val proxyClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(30.seconds)
            .connectTimeout(10.seconds)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Decrypts [streamUrl] and what it lists from now on. */
    fun register(streamUrl: String, playlistKey: ByteArray, mask: ByteArray) {
        streams[keyOf(streamUrl.toHttpUrl())] = Stream(mask.takeIf { it.size == MASK_SIZE } ?: FALLBACK_MASK, playlistKey)
    }

    /**
     * Url of [masterUrl] listing only the video playlist [variantUrl], with [audio] as the default.
     * Audio has to stay in the master playlist: players start separate tracks at 0:00, which drops
     * the offset some dubs have to the video.
     */
    fun variantUrl(masterUrl: String, variantUrl: String, audio: String): String = masterUrl.toHttpUrl().newBuilder()
        .addQueryParameter(VARIANT_PARAM, variantUrl.toHttpUrl().pathSegments.last())
        .addQueryParameter(AUDIO_PARAM, audio)
        .build().toString()

    // get() marks the stream as recently used, containsKey() does not
    override fun handles(url: HttpUrl): Boolean = streams[keyOf(url)] != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val proxyHeaders = sourceHeaders().newBuilder()
            .set("Accept", "*/*")
            .removeAll("Origin").removeAll("Referer")
            .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
            .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
            .add("Origin", flixCloudUrl)
            .add("Referer", "$flixCloudUrl/")
            .add("Sec-Fetch-Dest", "empty")
            .add("Sec-Fetch-Mode", "cors")
            .add("Sec-Fetch-Site", "same-site")
            .build()

        return try {
            if (url.contains(".m3u8")) fetchPlaylist(request, proxyHeaders) else fetchSegment(request, proxyHeaders)
        } catch (e: SocketTimeoutException) {
            // 503 so the player retries the segment instead of failing completely
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body(e.toString().toResponseBody())
                .build()
        }
    }

    /**
     * Streams a segment with on-the-fly XOR decoding: [FlixcloudSegmentSource] skips the fake
     * WebP/PNG header and decrypts the rest, so the player can start before the segment is done.
     */
    private fun fetchSegment(request: Request, proxyHeaders: Headers): Response {
        val response = proxyClient.newCall(request.newBuilder().headers(proxyHeaders).build()).execute()
        if (!response.isSuccessful) return response

        try {
            val source = response.body.source()

            // Up to 13 bytes: max 12-byte WebP header + 1 payload byte
            val headerBytes = source.peek().run {
                request(13)
                buffer.readByteArray(minOf(buffer.size, 13L))
            }

            val headerSize = detectHeader(headerBytes)
            if (headerSize == 0) return response

            val originalLength = response.body.contentLength()
            val outputLength = if (originalLength > 0) originalLength - headerSize else -1L
            val mask = streams[keyOf(request.url)]?.mask ?: FALLBACK_MASK
            val body = FlixcloudSegmentSource(source, mask, headerSize)
                .buffer()
                .asResponseBody(SEGMENT_TYPE, outputLength)

            return response.newBuilder()
                .removeHeader("Content-Length")
                .header("Content-Type", SEGMENT_TYPE.toString())
                .body(body)
                .build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun fetchPlaylist(request: Request, proxyHeaders: Headers): Response {
        // handles() found it, but newer streams may have pushed it out since
        val stream = streams[keyOf(request.url)] ?: throw IOException("Stream expired, reload the video")
        val upstreamUrl = request.url.newBuilder()
            .removeAllQueryParameters(VARIANT_PARAM)
            .removeAllQueryParameters(AUDIO_PARAM)
            .build()
        val upstream = request.newBuilder().url(upstreamUrl).headers(proxyHeaders).build()

        var response: Response? = null
        var attempt = 0
        while (response == null) {
            try {
                response = proxyClient.newCall(upstream).execute()
            } catch (e: SocketTimeoutException) {
                attempt++
                if (attempt >= 3) throw e
                Log.w("ReAnime", "Manifest timeout, retrying... (Attempt $attempt/3)")
            }
        }
        if (!response.isSuccessful) return response

        val bodyText = FlixCloudDecryptor.decryptPlaylist(response.body.string(), stream.playlistKey)

        val resolve = { uri: String ->
            request.url.resolve(uri)?.let { resolved ->
                val withToken = ensureToken(resolved, request.url)
                streams[keyOf(withToken)] = stream
                withToken.toString()
            } ?: uri
        }

        val modifiedText = bodyText.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> ""
                trimmed.startsWith("#") -> {
                    val cleanedLine = if (trimmed.startsWith("#EXT-X-STREAM-INF")) fixBandwidth(trimmed) else trimmed
                    val uri = URI_REGEX.find(cleanedLine)?.groupValues?.get(1).orEmpty()
                    if (uri.isNotEmpty()) cleanedLine.replace(URI_REGEX) { "URI=\"${resolve(uri)}\"" } else cleanedLine
                }
                else -> resolve(trimmed)
            }
        }

        // application/vnd.apple.mpegurl to match the CDN exactly
        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(selectVariant(modifiedText, request.url).toResponseBody(PLAYLIST_TYPE))
            .build()
    }

    private fun selectVariant(playlist: String, url: HttpUrl): String {
        val variant = url.queryParameter(VARIANT_PARAM) ?: return playlist
        val audio = url.queryParameter(AUDIO_PARAM).orEmpty()
        val lines = playlist.lines()
        val video = lines.indexOfFirst { it.toHttpUrlOrNull()?.pathSegments?.last() == variant }
        if (video < 1) return playlist
        val audios = lines.filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }
            .sortedByDescending { it.contains(audio, true) }
            .mapIndexed { i, line -> line.replace(DEFAULT_REGEX, if (i == 0) "DEFAULT=YES" else "DEFAULT=NO") }
        // Video first: FFmpeg takes the start time from the first playlist
        return (listOf("#EXTM3U", lines[video - 1], lines[video]) + audios).joinToString("\n")
    }

    /** Fix broken BANDWIDTH values so the player doesn't throttle the buffer. */
    private fun fixBandwidth(line: String): String {
        val peakBw = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val avgBw = AVERAGE_BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        if (peakBw == null || peakBw >= 100_000L) return line

        // Use average bandwidth if it's valid, else assume the provider forgot to convert Kbps to bps
        val finalBw = if (avgBw != null && avgBw > 100_000L) avgBw else peakBw * 1000L
        return line.replace(BANDWIDTH_REGEX, "BANDWIDTH=$finalBw")
    }

    /** Directory of [url]. */
    private fun keyOf(url: HttpUrl): String = url.host + url.encodedPath.substringBeforeLast('/') + "/"

    companion object {
        val flixCloudUrl = "https://flixcloud.cc"
        private const val MASK_SIZE = 16
        private const val MAX_STREAMS = 64

        private val FALLBACK_MASK = listOf(157, 42, 241, 71, 179, 142, 92, 112, 166, 25, 228, 59, 216, 98, 15, 197)
            .map { it.toByte() }
            .toByteArray()

        private val SEGMENT_TYPE = "video/mp2t".toMediaType()
        private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()

        // In the query, as the local proxy never receives a fragment
        private const val VARIANT_PARAM = "kei_variant"
        private const val AUDIO_PARAM = "kei_audio"

        private val DEFAULT_REGEX = Regex("DEFAULT=(YES|NO)")
        private val URI_REGEX = Regex("URI=\"(.*?)\"")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val AVERAGE_BANDWIDTH_REGEX = Regex("""AVERAGE-BANDWIDTH=(\d+)""")

        /** [url] with the token of the playlist that lists it, unless it has its own. */
        private fun ensureToken(url: HttpUrl, playlistUrl: HttpUrl): HttpUrl {
            val token = playlistUrl.queryParameter("token")
            if (token == null || url.queryParameter("token") != null) return url
            return url.newBuilder().addQueryParameter("token", token).build()
        }

        /**
         * Detect the fake image header type from the first bytes of a segment.
         *
         * Returns 12 for WebP (RIFF....WEBP), 8 for PNG signature, or 0 if
         * the data doesn't match either pattern (raw MPEG-TS passthrough).
         */
        private fun detectHeader(data: ByteArray): Int = when {
            data.size >= 12 &&
                data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
                data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
                data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
                data[10] == 0x42.toByte() && data[11] == 0x50.toByte() -> 12 // RIFF....WEBP
            data.size >= 8 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
                data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
                data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte() -> 8 // PNG sig
            else -> 0
        }
    }
}

/**
 * Okio [Source] that strips a flixcloud segment's fake image header and XOR-decrypts the payload
 * on the fly, in whatever chunks the network provides.
 *
 * @param upstream    The original OkHttp response body source.
 * @param mask        The 16-byte XOR mask (repeating).
 * @param skipBytes   Number of header bytes to skip (8 for PNG, 12 for WebP).
 */
private class FlixcloudSegmentSource(
    upstream: Source,
    private val mask: ByteArray,
    private val skipBytes: Int,
) : ForwardingSource(upstream) {

    private val temp = Buffer()
    private var bytesSkipped = 0
    private var xorIndex = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        // Phase 1: skip the image header bytes (runs only on the first reads)
        while (bytesSkipped < skipBytes) {
            val toSkip = (skipBytes - bytesSkipped).toLong()
            val skipped = super.read(Buffer(), toSkip)
            if (skipped == -1L) return -1L
            bytesSkipped += skipped.toInt()
        }

        // Phase 2: read payload, XOR it in place, move it to sink
        val n = super.read(temp, byteCount)
        if (n == -1L) return -1L

        temp.readAndWriteUnsafe().use { cursor ->
            while (cursor.next() != -1) {
                val data = cursor.data!!
                for (i in cursor.start until cursor.end) {
                    data[i] = (data[i].toInt() xor mask[xorIndex++ and 15].toInt()).toByte()
                }
            }
        }
        sink.write(temp, n)
        return n
    }
}
