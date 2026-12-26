package eu.kanade.tachiyomi.animeextension.all.rouvideo

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.InflaterSource
import okio.Source
import okio.buffer
import java.io.EOFException
import java.io.IOException
import java.util.zip.Inflater

/**
 * The site serves its HLS playlists and segments as PNG images, with the real data in a `roUd`
 * chunk: a flag byte, 1 when the rest is zlib-compressed, then the playlist or MPEG-TS data.
 *
 * FFmpeg refuses HLS segments whose path doesn't end in a media extension, so the unwrapped
 * playlists list the segments as `.ts`, which [intercept] maps back to the `.png` it fetches.
 */
internal object PngStream {
    /** `/hls/<id>/<id>-<resolution>/index.png` and its segments, on any of the CDN hosts. */
    fun isStreamUrl(url: HttpUrl): Boolean {
        val segments = url.pathSegments
        return segments.size == 4 &&
            segments[0] == "hls" &&
            segments[2].startsWith("${segments[1]}-") &&
            (segments[3].endsWith(PNG) || segments[3].endsWith(TS))
    }

    /** The data of a PNG [response], or [response] itself when it isn't one. */
    fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        val request = chain.request().newBuilder()
            .apply { if (isStreamUrl(url)) url(url.withLastSegmentSuffix(TS, PNG)) }
            // The data is only reachable from the start of the file
            .removeHeader("Range")
            .build()
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response

        return try {
            val source = response.body.source()
            if (!source.request(8) || !source.rangeEquals(0, SIGNATURE)) return response
            unwrap(response, source)
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun unwrap(response: Response, source: BufferedSource): Response {
        source.skip(8)
        while (true) {
            val length = source.readInt().toLong() and 0xFFFFFFFFL
            val type = source.readInt()
            // A flag byte and at least one byte of data
            if (type == DATA_CHUNK && length > 1) {
                val compressed = source.readByte() == 1.toByte()
                val data = FixedLengthSource(source, length - 1)
                val body = if (compressed) InflaterSource(data, Inflater()).buffer() else data.buffer()
                val isPlaylist = body.peek().run { request(7) && rangeEquals(0, PLAYLIST) }
                val mediaType = if (isPlaylist) "application/vnd.apple.mpegurl" else "video/mp2t"
                val playlist = if (isPlaylist) body.use { rewritePlaylist(it.readUtf8(), response.request.url) }.encodeUtf8() else null
                val contentLength = playlist?.size?.toLong() ?: if (compressed) -1L else length - 1
                return response.newBuilder()
                    .code(200)
                    .removeHeader("Content-Range")
                    .removeHeader("Content-Encoding")
                    .header("Content-Type", mediaType)
                    .apply {
                        if (contentLength >= 0) header("Content-Length", contentLength.toString()) else removeHeader("Content-Length")
                    }
                    .body(playlist?.toResponseBody(mediaType.toMediaType()) ?: body.asResponseBody(mediaType.toMediaType(), contentLength))
                    .build()
            }
            if (type == END_CHUNK) throw IOException("No video data in ${response.request.url}")
            source.skip(length + 4) // data and CRC
        }
    }

    private fun rewritePlaylist(playlist: String, playlistUrl: HttpUrl): String = playlist.lineSequence().joinToString("\n") { line ->
        val url = line.takeIf { it.isNotBlank() && !it.startsWith("#") }?.let { playlistUrl.resolve(it.trim()) }
        if (url != null && isStreamUrl(url)) url.withLastSegmentSuffix(PNG, TS).toString() else line
    }

    private fun HttpUrl.withLastSegmentSuffix(from: String, to: String): HttpUrl {
        val last = pathSegments.last()
        if (!last.endsWith(from)) return this
        return newBuilder().setPathSegment(pathSize - 1, last.removeSuffix(from) + to).build()
    }

    private class FixedLengthSource(
        private val source: BufferedSource,
        private var remaining: Long,
    ) : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (remaining == 0L) return -1L
            val read = source.read(sink, minOf(byteCount, remaining))
            if (read == -1L) throw EOFException("Truncated video data")
            remaining -= read
            return read
        }

        override fun timeout() = source.timeout()

        override fun close() = source.close()
    }

    private val SIGNATURE = "89504e470d0a1a0a".decodeHex()
    private val PLAYLIST = "#EXTM3U".encodeUtf8()
    private const val PNG = ".png"
    private const val TS = ".ts"
    private const val DATA_CHUNK = 0x726F5564 // roUd
    private const val END_CHUNK = 0x49454E44 // IEND
}
