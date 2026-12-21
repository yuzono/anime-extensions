package eu.kanade.tachiyomi.animeextension.en.watchroo

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.ByteString.Companion.decodeHex
import java.util.concurrent.ConcurrentHashMap

/**
 * The CDN serves every MPEG-TS segment behind a 1x1 PNG, which FFmpeg can probe as an image and then
 * play nothing. This drops the PNG, so the segment starts at its first TS packet.
 */
class SegmentInterceptor : StreamInterceptor {
    private val hosts = ConcurrentHashMap.newKeySet<String>()

    fun addHost(host: String) {
        hosts += host
    }

    // The path shape also covers urls the player still holds after the source was recreated.
    override fun handles(url: HttpUrl) = url.host in hosts || isCdnPath(url)

    private fun isCdnPath(url: HttpUrl): Boolean {
        val segments = url.pathSegments
        return segments.size == 2 && HEX_ID.matches(segments[0]) && CDN_FILE.matches(segments[1])
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        // Offsets in the segment shift once the PNG is dropped
        val response = chain.proceed(chain.request().newBuilder().removeHeader("Range").build())
        if (!response.isSuccessful) return response

        return try {
            val source = response.body.source()
            if (!source.request(8) || !source.rangeEquals(0, PNG_SIGNATURE)) return response
            source.skip(8)
            var skipped = 8L
            while (true) {
                val length = source.readInt().toLong() and 0xFFFFFFFFL
                val type = source.readInt()
                source.skip(length + 4) // data and CRC
                skipped += length + 12
                if (type == END_CHUNK) break
            }
            val contentLength = response.body.contentLength().let { if (it >= 0) it - skipped else -1L }
            response.newBuilder()
                .removeHeader("Content-Range")
                .header("Content-Type", TS_TYPE)
                .apply {
                    if (contentLength >= 0) header("Content-Length", contentLength.toString()) else removeHeader("Content-Length")
                }
                .body(source.asResponseBody(TS_TYPE.toMediaType(), contentLength))
                .build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    companion object {
        private val PNG_SIGNATURE = "89504e470d0a1a0a".decodeHex()
        private const val END_CHUNK = 0x49454E44 // IEND
        private const val TS_TYPE = "video/mp2t"
        private val HEX_ID = Regex("[0-9a-f]{32}")
        private val CDN_FILE = Regex("[0-9a-f]{32}\\.(?:m3u8|ts)")
    }
}
