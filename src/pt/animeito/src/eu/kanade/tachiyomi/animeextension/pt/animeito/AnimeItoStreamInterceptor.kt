package eu.kanade.tachiyomi.animeextension.pt.animeito

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal object AnimeItoStreamInterceptor : StreamInterceptor {
    private const val SEGMENT_NAME = "animeito-segment.ts"
    private val MPEG_TS_MEDIA_TYPE = "video/mp2t".toMediaType()
    private val VPTS_MAGIC = "TSPXOR1\u0000"

    private fun isPlaylist(url: HttpUrl): Boolean = url.host.endsWith("anidrive.click", ignoreCase = true) &&
        url.encodedPath.endsWith(".m3u8", ignoreCase = true)

    private fun isWrappedSegment(url: HttpUrl): Boolean = url.host.endsWith("anidrive.click", ignoreCase = true) &&
        url.pathSegments.lastOrNull() == SEGMENT_NAME

    private fun isRawSegment(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return url.host.endsWith("anidrive.click", ignoreCase = true) &&
            (path.endsWith(".image", ignoreCase = true) || path.endsWith(".png", ignoreCase = true))
    }

    override fun handles(url: HttpUrl): Boolean = isPlaylist(url) || isWrappedSegment(url) || isRawSegment(url)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder().removeHeader("Range").build()
        val url = request.url

        if (isPlaylist(url)) {
            return rewritePlaylist(chain.proceed(request))
        }

        val targetRequest = if (isWrappedSegment(url)) {
            val realUrl = url.newBuilder().removePathSegment(url.pathSize - 1).build()
            request.newBuilder().url(realUrl).build()
        } else {
            request
        }

        val response = chain.proceed(targetRequest)
        if (!response.isSuccessful) {
            return response
        }

        val body = response.body
        val bytes = body.bytes()
        val unwrapped = extractVpTsXor(bytes) ?: stripImagePrefix(bytes) ?: return response.newBuilder()
            .body(bytes.toResponseBody(body.contentType()))
            .build()

        return response.newBuilder()
            .removeHeader("Content-Length")
            .header("Content-Type", MPEG_TS_MEDIA_TYPE.toString())
            .body(unwrapped.toResponseBody(MPEG_TS_MEDIA_TYPE))
            .build()
    }

    private fun rewritePlaylist(response: Response): Response {
        if (!response.isSuccessful) return response
        val playlistUrl = response.request.url
        val body = response.body
        val playlist = body.string()
        val rewritten = playlist.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                line
            } else {
                val resolved = playlistUrl.resolve(trimmed) ?: return@joinToString line
                if (isRawSegment(resolved)) {
                    resolved.newBuilder().addPathSegment(SEGMENT_NAME).build().toString()
                } else {
                    resolved.toString()
                }
            }
        }
        return response.newBuilder()
            .removeHeader("Content-Length")
            .body(rewritten.toResponseBody(body.contentType()))
            .build()
    }

    private fun extractVpTsXor(data: ByteArray): ByteArray? {
        if (data.size < 32 ||
            data[0] != 0x89.toByte() ||
            data[1] != 0x50.toByte() ||
            data[2] != 0x4E.toByte() ||
            data[3] != 0x47.toByte()
        ) {
            return null
        }

        var pos = 8
        while (pos + 12 <= data.size) {
            val length = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            val isVpTs = data[pos + 4] == 'v'.code.toByte() &&
                data[pos + 5] == 'p'.code.toByte() &&
                data[pos + 6] == 'T'.code.toByte() &&
                data[pos + 7] == 's'.code.toByte()
            val payloadStart = pos + 8
            if (length < 0 || length > data.size - payloadStart) break
            val payloadEnd = payloadStart + length
            if (isVpTs && length > 8 && payloadEnd <= data.size) {
                val magic = String(data, payloadStart, 8, Charsets.US_ASCII)
                if (magic == VPTS_MAGIC) {
                    val tsStart = payloadStart + 8
                    val out = ByteArray(payloadEnd - tsStart)
                    for (i in out.indices) {
                        out[i] = (data[tsStart + i].toInt() xor 0xA5).toByte()
                    }
                    return out
                }
            }
            if (payloadEnd + 4 > data.size) break
            pos = payloadEnd + 4
        }
        return null
    }

    private fun stripImagePrefix(data: ByteArray): ByteArray? {
        val packetSize = 188
        val syncByte = 0x47.toByte()
        if (data.size < packetSize * 3) return null

        val limit = data.size - packetSize * 2
        for (i in 0 until limit) {
            if (data[i] == syncByte &&
                data[i + packetSize] == syncByte &&
                data[i + packetSize * 2] == syncByte
            ) {
                return if (i == 0) null else data.copyOfRange(i, data.size)
            }
        }
        return null
    }
}
