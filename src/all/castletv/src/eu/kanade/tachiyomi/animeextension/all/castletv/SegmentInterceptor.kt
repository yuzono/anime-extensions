package eu.kanade.tachiyomi.animeextension.all.castletv

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.ConcurrentHashMap

/**
 * The CDN names its MPEG-TS segments `.jpg`, which FFmpeg refuses to open as a video. Playlists get a
 * [SEGMENT_NAME] path segment after each segment url, and [intercept] removes it again.
 */
class SegmentInterceptor : StreamInterceptor {
    private val hosts = ConcurrentHashMap.newKeySet<String>()

    /** Only the playlists on the hosts of the added ones are rewritten. */
    fun addPlaylist(url: String) {
        url.toHttpUrlOrNull()?.let { hosts += it.host }
    }

    override fun handles(url: HttpUrl) = url.host in hosts && (isPlaylist(url) || isSegment(url))

    private fun isPlaylist(url: HttpUrl) = url.encodedPath.endsWith(".m3u8")

    private fun isSegment(url: HttpUrl) = url.pathSegments.last() == SEGMENT_NAME

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (isSegment(url)) {
            val realUrl = url.newBuilder().removePathSegment(url.pathSize - 1).build()
            return chain.proceed(request.newBuilder().url(realUrl).build())
        }
        // The rewritten playlist is longer, so it can only be served whole
        return rewritePlaylist(chain.proceed(request.newBuilder().removeHeader("Range").build()))
    }

    private fun rewritePlaylist(response: Response): Response {
        if (!response.isSuccessful) return response
        val playlistUrl = response.request.url
        val body = response.body
        val playlist = body.string().lineSequence().joinToString("\n") { line ->
            val url = line.trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }?.let(playlistUrl::resolve)
                ?: return@joinToString line
            hosts += url.host
            if (isPlaylist(url)) url.toString() else url.newBuilder().addPathSegment(SEGMENT_NAME).build().toString()
        }
        return response.newBuilder()
            .removeHeader("Content-Length")
            .body(playlist.toResponseBody(body.contentType()))
            .build()
    }

    private companion object {
        const val SEGMENT_NAME = "segment.ts"
    }
}
