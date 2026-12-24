package eu.kanade.tachiyomi.animeextension.en.anigato

import android.util.Base64
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Playlists and segments that Anikku's player cannot open as served:
 * Self masters are SELFP1-sealed, and segments are MPEG-TS under image names
 * (`.png`, `.gif`, `.jpg`) that FFmpeg refuses. Playlists are rewritten so each
 * segment url ends with [SEGMENT_NAME]; [intercept] strips that suffix again,
 * decrypts Self playlists, and labels the segments as video.
 */
class AnigatoStreamInterceptor(
    private val siteHost: () -> String,
) : StreamInterceptor {

    override fun handles(url: HttpUrl): Boolean {
        val host = url.host
        return (host == siteHost() && isSiteStream(url)) || isStreamHost(host)
    }

    private fun isStreamHost(host: String) = host == TNS_HOST || host == MEGAPLAYS_HOST || host.endsWith(".$MEGAPLAYS_HOST")

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (isSegment(url)) {
            val realUrl = url.newBuilder().removePathSegment(url.pathSize - 1).build()
            return labelSegment(chain.proceed(request.newBuilder().url(realUrl).build()))
        }
        if (isPlaylist(url) || url.encodedPath.startsWith(STREAM_API_PREFIX)) {
            return rewritePlaylist(chain.proceed(request.newBuilder().removeHeader("Range").build()))
        }
        return chain.proceed(request)
    }

    // By prefix only: [SEGMENT_NAME] can be added to any path, and must not let other pages through
    private fun isSiteStream(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return path.startsWith(STREAM_API_PREFIX) ||
            path.startsWith("/m3/") ||
            path.startsWith("/api/sub") ||
            EPISODE_STREAM_PATH.containsMatchIn(path)
    }

    private fun isPlaylist(url: HttpUrl) = url.encodedPath.endsWith(".m3u8") ||
        url.encodedPath == PROXY_PATH

    private fun isSegment(url: HttpUrl) = url.pathSegments.lastOrNull() == SEGMENT_NAME

    // Site urls don't always tell a playlist from binary data, so the body decides
    private fun rewritePlaylist(response: Response): Response {
        if (!response.isSuccessful) return response
        val head = response.peekBody(PLAYLIST_MARK_SIZE).string()
        if (head != HLS_MARK && head != SELFP1_PREFIX) return response

        return response.use {
            val playlistUrl = response.request.url
            val raw = response.body.string()
            val playlist = if (head == SELFP1_PREFIX) decryptSelfPlaylist(raw.trim(), playlistUrl) else raw
            val listsSegments = "#EXTINF" in playlist
            val rewritten = playlist.lineSequence().joinToString("\n") { rewritePlaylistLine(it.trim(), playlistUrl, listsSegments) }
            response.newBuilder()
                .removeHeader("Content-Length")
                .header("Content-Type", HLS_MIME)
                .body(rewritten.toResponseBody(HLS_MEDIA_TYPE))
                .build()
        }
    }

    private fun rewritePlaylistLine(line: String, playlistUrl: HttpUrl, listsSegments: Boolean): String {
        if (line.isEmpty()) return line
        if (line.startsWith("#")) {
            val isSegment = line.startsWith("#EXT-X-MAP")
            return URI_ATTR.replace(line) { match ->
                "URI=\"${rewriteUri(match.groupValues[1], playlistUrl, isSegment)}\""
            }
        }
        return rewriteUri(line, playlistUrl, listsSegments)
    }

    private fun rewriteUri(uri: String, playlistUrl: HttpUrl, isSegment: Boolean): String {
        val resolved = playlistUrl.resolve(uri) ?: return uri
        // Only urls that come back through here can lose the suffix again
        return (if (isSegment && handles(resolved)) resolved.newBuilder().addPathSegment(SEGMENT_NAME).build() else resolved).toString()
    }

    private fun labelSegment(response: Response): Response {
        if (!response.isSuccessful) return response
        val body = response.body
        return response.newBuilder()
            .body(body.source().asResponseBody(TS_MEDIA_TYPE, body.contentLength()))
            .build()
    }

    private fun decryptSelfPlaylist(payload: String, url: HttpUrl): String = try {
        val token = url.queryParameter("t").orEmpty()
        val raw = Base64.decode(payload.removePrefix(SELFP1_PREFIX), Base64.URL_SAFE)

        val keyBytes = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(token.toByteArray(), "HmacSHA256"))
            doFinal("selfplay|${url.encodedPath}".toByteArray())
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, raw, 0, GCM_IV_SIZE))
        }
        String(cipher.doFinal(raw, GCM_IV_SIZE, raw.size - GCM_IV_SIZE))
    } catch (e: GeneralSecurityException) {
        throw IOException("Can't decrypt the Self playlist", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("Can't decrypt the Self playlist", e)
    }

    private companion object {
        const val TNS_HOST = "totallynotsegments.site"
        const val MEGAPLAYS_HOST = "megaplays.se"
        const val STREAM_API_PREFIX = "/api/stream/"
        const val PROXY_PATH = "/api/stream/proxy"
        const val SEGMENT_NAME = "segment.ts"
        const val HLS_MARK = "#EXTM3U"
        const val SELFP1_PREFIX = "SELFP1."
        const val PLAYLIST_MARK_SIZE = 7L // of both marks above
        const val GCM_IV_SIZE = 12
        const val HLS_MIME = "application/vnd.apple.mpegurl"
        val HLS_MEDIA_TYPE = HLS_MIME.toMediaType()
        val TS_MEDIA_TYPE = "video/mp2t".toMediaType()
        val EPISODE_STREAM_PATH = Regex("""^/\d+/\d+/(?:sub|dub)/""")
        val URI_ATTR = Regex("""URI="([^"]+)"""")
    }
}
