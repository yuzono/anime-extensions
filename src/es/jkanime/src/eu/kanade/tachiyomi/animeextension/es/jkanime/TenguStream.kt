package eu.kanade.tachiyomi.animeextension.es.jkanime

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * The Tengu player's playlists, on `*.playmudos.com`, list MPEG-TS segments hidden on image
 * CDNs (`*.tiktokcdn.com`, `*.ibyteimg.com`): each one starts with a small PNG or WebP that the site's player skips. FFmpeg won't play
 * a segment whose path doesn't end in a media extension, nor one that starts with an image.
 *
 * Playlists get a [SEGMENT_MARKER] path segment after such segments, and [intercept] fetches the
 * real url and drops everything before the first MPEG-TS packet.
 */
internal object TenguStream : StreamInterceptor {
    override fun handles(url: HttpUrl) = isPlaylist(url) || (isImageCdn(url) && url.pathSegments.last() == SEGMENT_MARKER)

    private fun isPlaylist(url: HttpUrl) = url.host.endsWith(".playmudos.com") && url.encodedPath.endsWith(".m3u8")

    private fun isImageCdn(url: HttpUrl) = IMAGE_CDNS.any(url.host::endsWith)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        return if (isPlaylist(url)) {
            // The playlist is rewritten whole
            playlist(chain.proceed(request.newBuilder().removeHeader("Range").build()))
        } else {
            val realUrl = url.newBuilder().removePathSegment(url.pathSize - 1).build()
            // The data is only found from the start of the file
            segment(chain.proceed(request.newBuilder().url(realUrl).removeHeader("Range").build()))
        }
    }

    private fun playlist(response: Response): Response {
        if (!response.isSuccessful) return response
        val playlistUrl = response.request.url
        val body = response.body
        val rewritten = body.string().lineSequence().joinToString("\n") { line ->
            val segmentUrl = line.trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }
                ?.let(playlistUrl::resolve)
                ?.takeIf(::isImageCdn)
            segmentUrl?.newBuilder()?.addPathSegment(SEGMENT_MARKER)?.build()?.toString() ?: line
        }
        return response.newBuilder()
            .code(200)
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Range")
            .body(rewritten.toResponseBody(body.contentType() ?: PLAYLIST_TYPE))
            .build()
    }

    private fun segment(response: Response): Response {
        if (!response.isSuccessful) return response
        try {
            val source = response.body.source()
            source.request(SCAN_LIMIT)
            val buffer = source.buffer
            var start = buffer.indexOf(SYNC_BYTE)
            while (start != -1L && !(1..2).all { buffer.byteAt(start + it * PACKET_SIZE) == SYNC_BYTE }) {
                start = buffer.indexOf(SYNC_BYTE, start + 1)
            }
            val newResponse = response.newBuilder()
                .code(200)
                .removeHeader("Content-Length")
                .removeHeader("Content-Range")
                .header("Content-Type", TS_TYPE.toString())
            if (start == -1L) {
                // A placeholder image with no video
                response.close()
                return newResponse.body(ByteArray(0).toResponseBody(TS_TYPE)).build()
            }
            source.skip(start)
            return newResponse.body(source.asResponseBody(TS_TYPE)).build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun Buffer.byteAt(index: Long): Byte? = if (index < size) get(index) else null

    private val IMAGE_CDNS = listOf(".tiktokcdn.com", ".ibyteimg.com")
    private const val SEGMENT_MARKER = "jkanime-segment.ts"
    private const val SYNC_BYTE: Byte = 0x47
    private const val PACKET_SIZE = 188L
    private const val SCAN_LIMIT = 64 * 1024L
    private val TS_TYPE = "video/mp2t".toMediaType()
    private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()
}
