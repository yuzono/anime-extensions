package eu.kanade.tachiyomi.animeextension.es.mundodonghua

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.ByteBuffer

/**
 * FFmpeg's DASH demuxer reads one track per representation, so an fMP4 playlist with audio and video
 * together has to be served as two, each hiding the other track. The url's fragment is the track to keep.
 */
object TrackInterceptor : Interceptor {
    const val VIDEO = "vide"
    const val AUDIO = "soun"

    private val MAP_REGEX = Regex("""(#EXT-X-MAP:URI="[^"#]+)""")

    override fun intercept(chain: Interceptor.Chain): Response {
        val track = chain.request().url.fragment
        val response = chain.proceed(chain.request())
        if (!response.isSuccessful || (track != VIDEO && track != AUDIO)) return response

        val type = response.body.contentType()
        val bytes = response.body.bytes()
        val text = bytes.toString(Charsets.ISO_8859_1)
        val body = if (text.startsWith("#EXTM3U")) {
            text.replace(MAP_REGEX, "$1#$track").toByteArray(Charsets.ISO_8859_1)
        } else {
            bytes.apply { hideOtherTracks(text, track) }
        }
        return response.newBuilder().body(body.toResponseBody(type)).build()
    }

    /** Turns the other tracks' `trak` boxes into padding, which makes FFmpeg skip their samples. */
    private fun ByteArray.hideOtherTracks(text: String, track: String) {
        var trak = text.indexOf("trak")
        while (trak != -1) {
            val handler = text.indexOf("hdlr", trak)
            if (handler != -1 && !text.startsWith(track, handler + 12)) {
                "free".toByteArray().copyInto(this, trak)
            }
            // A box starts with its size, right before its name
            val end = trak - 4 + ByteBuffer.wrap(this).getInt(trak - 4)
            trak = text.indexOf("trak", maxOf(end, trak + 4))
        }
    }
}
