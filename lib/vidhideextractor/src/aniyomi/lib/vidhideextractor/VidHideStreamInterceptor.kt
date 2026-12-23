package aniyomi.lib.vidhideextractor

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes the `tiktok` playlists of the EarnVids player playable: their MPEG-TS segments sit on an
 * image CDN, each behind a 1x1 image. FFmpeg reads such a segment as a picture, and refuses it
 * anyway because its path has no media extension.
 *
 * Playlists get a [SEGMENT_NAME] path segment after each segment url; [intercept] removes it again,
 * and drops everything before the first MPEG-TS packet.
 *
 * To get these streams, an `AniSource` passes the same instance to [VidHideExtractor] and lists it
 * in `streamInterceptors`.
 */
class VidHideStreamInterceptor : StreamInterceptor {
    private val playlists = ConcurrentHashMap.newKeySet<HttpUrl>()
    private val segmentHosts = ConcurrentHashMap.newKeySet<String>()

    /** Registers the video and audio playlists of [videos], the only ones rewritten. */
    internal fun addPlaylists(videos: List<Video>) {
        videos.flatMap { video -> video.audioTracks.map { it.url } + video.videoUrl }
            .mapNotNullTo(playlists) { it.toHttpUrlOrNull() }
    }

    override fun handles(url: HttpUrl) = isSegment(url) || url in playlists

    private fun isSegment(url: HttpUrl) = url.pathSegments.last() == SEGMENT_NAME && url.host in segmentHosts

    override fun intercept(chain: Interceptor.Chain): Response {
        // Offsets differ from the original file's once it is rewritten
        val request = chain.request().newBuilder().removeHeader("Range").build()
        val url = request.url
        if (!isSegment(url)) return rewritePlaylist(chain.proceed(request))

        val realUrl = url.newBuilder().removePathSegment(url.pathSize - 1).build()
        return dropImage(chain.proceed(request.newBuilder().url(realUrl).build()))
    }

    private fun rewritePlaylist(response: Response): Response {
        if (!response.isSuccessful) return response
        val playlistUrl = response.request.url
        val body = response.body
        val playlist = body.string()
        val rewritten = playlist.lineSequence().joinToString("\n") { line ->
            line.trim()
                .takeIf { it.isNotEmpty() && !it.startsWith("#") }
                ?.let(playlistUrl::resolve)
                ?.also { segmentHosts += it.host }
                ?.newBuilder()?.addPathSegment(SEGMENT_NAME)?.build()?.toString()
                ?: line
        }
        return response.newBuilder()
            .removeHeader("Content-Length")
            .body(rewritten.toResponseBody(body.contentType()))
            .build()
    }

    private fun dropImage(response: Response): Response {
        if (!response.isSuccessful) return response
        return try {
            val body = response.body
            val source = body.source()
            source.request(SCAN_LIMIT)
            val start = source.buffer.firstTsPacket()
            // Not hidden in a way this knows: let the player report it
            if (start == -1L) return response
            source.skip(start)
            val length = body.contentLength().let { if (it >= 0) it - start else -1L }
            response.newBuilder()
                .header("Content-Type", TS_TYPE.toString())
                .apply { if (length >= 0) header("Content-Length", length.toString()) }
                .body(source.asResponseBody(TS_TYPE, length))
                .build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    /** The first sync byte that is repeated at the start of the next packets, or -1. */
    private fun Buffer.firstTsPacket(): Long {
        var start = indexOf(SYNC_BYTE)
        while (start != -1L) {
            val isPacket = (1..2).all { packet ->
                val next = start + packet * PACKET_SIZE
                next < size && get(next) == SYNC_BYTE
            }
            if (isPacket) return start
            start = indexOf(SYNC_BYTE, start + 1)
        }
        return -1L
    }

    private companion object {
        const val SEGMENT_NAME = "vidhide-segment.ts"
        const val SYNC_BYTE: Byte = 0x47
        const val PACKET_SIZE = 188L
        const val SCAN_LIMIT = 64 * 1024L
        val TS_TYPE = "video/mp2t".toMediaType()
    }
}
