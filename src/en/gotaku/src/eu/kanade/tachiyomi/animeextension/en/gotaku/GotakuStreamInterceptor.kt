package eu.kanade.tachiyomi.animeextension.en.gotaku

import android.util.Log
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

/**
 * Plays Gotaku CDN streams through AniSource's stream proxy. Playlists are
 * AES/GCM encrypted (key = HKDF of the manifest keySeed and the url's own
 * token, info "pl|v1"), segment prefixes are obfuscated (manifest
 * `obf.segmentBytes`), and captions are nonce-sealed — the same crypto the old
 * local ProxyServer applied, now applied in-flight for urls this interceptor
 * handles.
 */
class GotakuStreamInterceptor(
    private val siteHeaders: () -> Headers,
    private val rootUrl: () -> String,
) : StreamInterceptor {

    private class StreamState(
        val keySeed: ByteArray?, // null => playlists are plaintext
        val segmentBytes: Int, // 0 => segments pass through
        val referer: String?, // set => overrides Referer/Origin (download path)
    )

    // Exact-url keyed: every registered playlist, segment and key url maps to
    // its stream's state — no directory inference, so sibling urls (plain
    // assets, other streams' playlists) can never inherit another stream's
    // crypto params. Access-ordered: the first key is the least recently used;
    // eviction is manual, see [evictIfNeeded].
    private val streams: MutableMap<String, StreamState> = Collections.synchronizedMap(
        LinkedHashMap(16, 0.75f, true),
    )

    /** HLS key urls, registered exactly: they must pass through byte-exact. */
    private val keyUrls: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Playlist urls, registered exactly: dispatch before the segment branch,
     *  and eviction must not drop their state. */
    private val playlistUrls: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /**
     * Caption urls registered exactly -> their seal nonce. Kept apart from
     * stream state: captions decrypt with the handshake nonce, not the stream
     * seed, whatever directory they share with playlists or segments.
     */
    private val captionNonces: MutableMap<String, ByteArray?> = Collections.synchronizedMap(mutableMapOf())

    private val proxyClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(30.seconds)
            .connectTimeout(10.seconds)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // ============================ Registration ============================

    /** Registers a manifest and its crypto params; call once per extracted video. */
    fun registerStream(manifestUrl: HttpUrl, keySeed: String, segmentBytes: Int, referer: String? = null) {
        streams[manifestUrl.toString()] = StreamState(
            keySeed.takeIf { it.isNotBlank() }?.let { Crypto.b64UrlDecode(it) },
            segmentBytes,
            referer = referer,
        )
        playlistUrls += manifestUrl.toString()
        evictIfNeeded()
    }

    /** Registers caption urls, decrypted with the manifest handshake's nonce. */
    fun registerCaptions(urls: List<String>, nonce: ByteArray?) {
        urls.forEach { url ->
            url.toHttpUrlOrNull()?.let { captionNonces[it.toString()] = nonce }
        }
    }

    override fun handles(url: HttpUrl): Boolean {
        val key = url.toString()
        return key in keyUrls ||
            key in playlistUrls ||
            key in captionNonces ||
            key in streams
    }

    // ============================== Dispatch ==============================
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val state = streams[url.toString()]
        if (state == null &&
            url.toString() !in keyUrls &&
            url.toString() !in captionNonces
        ) {
            return chain.proceed(request)
        }

        val headers = cdnHeaders(state?.referer)
        // HEAD carries no body: skip decrypt/rewrite and answer with the upstream metadata.
        if (request.method.equals("HEAD", ignoreCase = true)) return passthrough(request, headers)
        return try {
            when {
                url.toString() in keyUrls -> passthrough(request, headers)
                url.toString() in playlistUrls -> fetchPlaylist(request, headers, state)
                url.toString() in captionNonces -> fetchCaption(request, headers, captionNonces.getValue(url.toString()))
                state?.keySeed == null || state.segmentBytes <= 0 -> passthrough(request, headers)
                else -> fetchSegment(request, headers, state)
            }
        } catch (e: SocketTimeoutException) {
            // 503: the player retries the segment instead of failing playback
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body(e.toString().toResponseBody(null))
                .build()
        }
    }

    // ============================= Manifests ==============================
    private fun fetchPlaylist(request: Request, headers: Headers, state: StreamState?): Response {
        val upstream = request.newBuilder().headers(headers).build()

        var response: Response? = null
        var attempt = 0
        while (response == null) {
            try {
                response = proxyClient.newCall(upstream).execute()
            } catch (e: SocketTimeoutException) {
                attempt++
                if (attempt >= 3) throw e
                Log.w(TAG, "Manifest timeout, retrying ($attempt/3)")
            }
        }
        if (!response.isSuccessful) return response

        val bodyBytes = response.body.bytes()
        val rawText = try {
            decryptPlaylist(bodyBytes, request.url, state)
        } catch (e: Exception) {
            response.close()
            Log.w(TAG, "Playlist decrypt failed: ${request.url} - ${e.message}")
            throw e
        }

        val rewritten = rewritePlaylistText(rawText, request.url, state, childrenArePlaylists = rawText.contains("#EXT-X-STREAM-INF"))
        return response.newBuilder()
            .header("Content-Type", PLAYLIST_TYPE.toString())
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(rewritten.toResponseBody(PLAYLIST_TYPE))
            .build()
    }

    private fun decryptPlaylist(bodyBytes: ByteArray, url: HttpUrl, state: StreamState?): String {
        val keySeed = state?.keySeed ?: return String(bodyBytes, Charsets.UTF_8)

        val token = url.queryParameter("token") ?: url.pathSegments.getOrNull(3).orEmpty()
        val playlistKey = SecretKeySpec(
            Crypto.hkdfSha256(keySeed, token.toByteArray(), "pl|v1".toByteArray(), 32),
            "AES",
        )
        val iv = bodyBytes.copyOfRange(0, 12)
        val ct = bodyBytes.copyOfRange(12, bodyBytes.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, playlistKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            val asText = String(bodyBytes, Charsets.UTF_8)
            if (asText.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U")) {
                asText
            } else {
                throw e
            }
        }
    }

    /**
     * Resolves every url in a decrypted playlist against the real manifest url
     * and registers it, so the framework proxies children with this stream's
     * crypto params. Lines keep their real urls — the proxy rewrite is the
     * framework's job.
     */
    private fun rewritePlaylistText(text: String, parent: HttpUrl, state: StreamState?, childrenArePlaylists: Boolean): String = text.split("\n").joinToString("\n") { line ->
        val trimmed = line.trim()
        when {
            trimmed.isEmpty() -> line
            trimmed.startsWith("#") -> rewriteTagLine(trimmed, parent, state)
            else -> {
                val resolved = parent.resolve(trimmed)?.toString() ?: trimmed
                registerChild(resolved, state, isPlaylist = childrenArePlaylists)
                resolved
            }
        }
    }

    private fun rewriteTagLine(line: String, parent: HttpUrl, state: StreamState?): String {
        if (!line.contains("URI=\"")) return line
        val uri = URI_REGEX.find(line)?.groups?.get(1)?.value?.takeIf { it.isNotEmpty() } ?: return line
        val resolved = parent.resolve(uri)?.toString() ?: return line

        when {
            line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-SESSION-KEY") -> keyUrls += resolved
            line.startsWith("#EXT-X-MEDIA") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF") -> {
                // Rendition playlists; subtitles pass through unencrypted.
                val isSubtitles = line.startsWith("#EXT-X-MEDIA") && line.contains("TYPE=SUBTITLES")
                registerChild(
                    resolved,
                    if (isSubtitles) StreamState(null, 0, state?.referer) else state,
                    isPlaylist = true,
                )
            }
            else -> {
                registerChild(resolved, state, isPlaylist = false)
            }
        }
        // Lambda form: $ characters in URLs must not be read as group refs.
        return URI_REGEX.replace(line) { "URI=\"$resolved\"" }
    }

    private fun registerChild(url: String, state: StreamState?, isPlaylist: Boolean) {
        streams[url] = state ?: StreamState(null, 0, null)
        if (isPlaylist) playlistUrls += url
        evictIfNeeded()
    }

    private fun evictIfNeeded() {
        synchronized(streams) {
            while (streams.size > MAX_ENTRIES) {
                val victim = streams.keys.firstOrNull { it !in playlistUrls }
                    ?: streams.keys.firstOrNull() ?: return
                streams.remove(victim)
            }
        }
    }

    // ============================== Segments ==============================
    private fun fetchSegment(request: Request, headers: Headers, state: StreamState): Response {
        val key = state.keySeed ?: return passthrough(request, headers)
        val rangeStart = request.header("Range")
            ?.let { RANGE_START_REGEX.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
        val upstream = request.newBuilder().headers(headers).apply {
            if (rangeStart > 0) header("Range", "bytes=$rangeStart-")
        }.build()

        val response = proxyClient.newCall(upstream).execute()
        if (!response.isSuccessful) return response

        try {
            val source = response.body.source()
            val actualStart = if (response.code == 206) rangeStart else 0L

            // 3 TS packets = 3 sync bytes (~24 bits) of plaintext evidence
            val head = try {
                val peek = source.peek()
                peek.request(384)
                if (peek.buffer.size > 0) peek.readByteArray(minOf(peek.buffer.size, 384L)) else ByteArray(0)
            } catch (_: Exception) {
                ByteArray(0)
            }

            val isPlaintext = head.isNotEmpty() && Crypto.looksLikeMedia(head)

            // Oracle: only judge candidates on a sample big enough to verify boundaries —
            // an 8-byte peek can't distinguish a right answer from a 1/256 coincidence.
            if (!isPlaintext && actualStart == 0L && head.size >= 189 && counterFullPath == null) {
                for (candidate in booleanArrayOf(true, false)) {
                    val decrypted = Crypto.decryptPrefix(head, request.url.toString(), key, candidate, state.segmentBytes) ?: continue
                    if (Crypto.looksLikeMedia(decrypted)) {
                        counterFullPath = candidate
                        Log.i(TAG, "Counter interpretation: ${if (candidate) "full URL" else "path only"}")
                        break
                    }
                }
            }

            val body = if (isPlaintext) {
                response.body
            } else {
                SegmentSource(source, key, request.url.toString(), state.segmentBytes, actualStart, counterFullPath ?: true)
                    .buffer()
                    .asResponseBody(response.body.contentType() ?: SEGMENT_TYPE, response.body.contentLength())
            }
            return response.newBuilder().body(body).build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    /**
     * Runtime oracle for the drop(2) ambiguity in the site's counter code.
     * Learns once, on the first segment whose head doesn't already look like
     * media, then sticks for the interceptor's lifetime. Null = undetected.
     */
    @Volatile
    private var counterFullPath: Boolean? = null

    // ====================== Passthrough & Subtitles =======================
    private fun passthrough(request: Request, headers: Headers): Response = proxyClient.newCall(request.newBuilder().headers(headers).build()).execute()

    private fun fetchCaption(request: Request, headers: Headers, nonce: ByteArray?): Response {
        val reqHeaders = headers.newBuilder()
            .set("Accept", "text/plain, */*")
            .build()
        val response = proxyClient.newCall(request.newBuilder().headers(reqHeaders).build()).execute()
        if (!response.isSuccessful) return response

        val bodyString = try {
            // Bounded read: buffer up to MAX_CAPTION_BYTES + 1, reject oversize
            // (works for chunked responses too — counts bytes, not Content-Length)
            val source = response.body.source()
            source.request(MAX_CAPTION_BYTES + 1L)
            if (source.buffer.size > MAX_CAPTION_BYTES) {
                response.close()
                Log.w(TAG, "Caption too large (${source.buffer.size}B): ${request.url}")
                return internalError(request, "Caption too large")
            }
            source.readUtf8().trim()
        } catch (e: SocketTimeoutException) {
            response.close()
            throw e
        } catch (_: Exception) {
            response.close()
            throw SocketTimeoutException("Caption read error")
        }
        val plaintext = nonce?.let {
            Crypto.decryptCaption(bodyString, it) ?: Crypto.decryptManifest(bodyString, it)
        } ?: bodyString
        val bytes = plaintext.toByteArray(Charsets.UTF_8)
        val contentType = when {
            request.url.encodedPath.endsWith(".ass", true) -> "text/x-ass"
            request.url.encodedPath.endsWith(".srt", true) -> "application/x-subrip"
            else -> "text/vtt"
        }.toMediaType()
        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(bytes.toResponseBody(contentType))
            .build()
    }

    // ============================= Headers ================================
    private fun internalError(request: Request, message: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(500)
        .message("Internal Error")
        .body(message.toResponseBody(null))
        .build()

    private fun cdnHeaders(refererOverride: String?): Headers {
        val root = rootUrl()
        return siteHeaders().newBuilder()
            .set("Accept", "*/*")
            .set("Referer", "$root/")
            .set("Origin", root)
            .removeAll("Accept-Encoding")
            .apply {
                if (refererOverride != null) {
                    set("Referer", refererOverride)
                    set("Origin", refererOverride.trimEnd('/'))
                    set("Sec-Fetch-Dest", "empty")
                    set("Sec-Fetch-Mode", "cors")
                    set("Sec-Fetch-Site", "cross-site")
                }
            }
            .build()
    }

    companion object {
        private const val TAG = "GotakuProxy"

        private const val MAX_ENTRIES = 16384

        private const val MAX_CAPTION_BYTES = 512 * 1024

        private val URI_REGEX = Regex("URI=\"(.*?)\"")
        private val RANGE_START_REGEX = Regex("""bytes=(\d+)-""")

        private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()
        private val SEGMENT_TYPE = "video/mp2t".toMediaType()
    }
}
