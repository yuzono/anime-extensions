package eu.kanade.tachiyomi.animeextension.es.lacartoons

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import kotlin.math.roundToLong

/**
 * Serves the HLS playlists of a video and of its audio tracks as one DASH manifest.
 *
 * The app's FFmpeg (7.1) can't seek in HLS with fMP4 segments: it reads the new segment with the
 * index of the previous one, so the picture freezes. With DASH it reopens the stream instead.
 */
class DashInterceptor : StreamInterceptor {

    /** The [video] with a url this handles. Its playlist and [Video.audioTracks] must be fMP4 HLS. */
    fun toDash(video: Video, referer: String): Video {
        val url = video.videoUrl.toHttpUrl().newBuilder()
            .addQueryParameter(REFERER_PARAM, referer)
            .addQueryParameter(MANIFEST_PARAM, "1")
            .apply { video.audioTracks.forEach { addQueryParameter(AUDIO_PARAM, "${it.url} ${it.lang}") } }
            .build()
        return video.copy(videoUrl = url.toString(), audioTracks = emptyList())
    }

    // FFmpeg requests DASH segments without the video's headers, so their urls carry the referer too
    override fun handles(url: HttpUrl): Boolean = url.queryParameter(REFERER_PARAM) != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        val referer = url.queryParameter(REFERER_PARAM)!!
        val request = chain.request().newBuilder()
            .url(url.newBuilder().apply { PARAMS.forEach(::removeAllQueryParameters) }.build())
            .header("Referer", referer)
            .build()
        if (url.queryParameter(MANIFEST_PARAM) == null) return chain.proceed(request)

        fun playlist(playlistUrl: HttpUrl): Playlist {
            val playlistRequest = request.newBuilder().url(playlistUrl).get().removeHeader("Range").build()
            return chain.proceed(playlistRequest).use { response ->
                if (!response.isSuccessful) throw IOException("HTTP error ${response.code}")
                parsePlaylist(response.body.string()) { uri ->
                    playlistUrl.resolve(uri)!!.newBuilder().addQueryParameter(REFERER_PARAM, referer).build()
                }
            }
        }

        val video = playlist(request.url)
        val audios = url.queryParameterValues(AUDIO_PARAM).filterNotNull().map { audio ->
            audio.substringAfter(' ') to playlist(audio.substringBefore(' ').toHttpUrl())
        }
        return Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(manifest(video, audios).toResponseBody(DASH_TYPE))
            .build()
    }

    private class Playlist(val initUrl: HttpUrl, val segments: List<Segment>)

    private class Segment(val durationMs: Long, val url: HttpUrl)

    private fun parsePlaylist(content: String, resolve: (String) -> HttpUrl): Playlist {
        val initUri = INIT_REGEX.find(content)?.groupValues?.get(1) ?: throw IOException("Not an fMP4 playlist")
        val segments = SEGMENT_REGEX.findAll(content).map { match ->
            val (duration, uri) = match.destructured
            Segment((duration.toDouble() * 1000).roundToLong(), resolve(uri))
        }
        return Playlist(resolve(initUri), segments.toList())
    }

    // FFmpeg only reads the timeline of a segment list from the adaptation set
    private fun manifest(video: Playlist, audios: List<Pair<String, Playlist>>): String = buildString {
        fun adaptationSet(id: Int, type: String, lang: String?, playlist: Playlist) {
            append("""<AdaptationSet contentType="$type" mimeType="$type/mp4"""")
            if (!lang.isNullOrEmpty()) append(""" lang="${lang.xmlEscape()}"""")
            append("""><SegmentList timescale="1000"><SegmentTimeline>""")
            playlist.segments.forEach { append("""<S d="${it.durationMs}"/>""") }
            append("""</SegmentTimeline></SegmentList><Representation id="$id" bandwidth="1"><SegmentList>""")
            append("""<Initialization sourceURL="${playlist.initUrl.toString().xmlEscape()}"/>""")
            playlist.segments.forEach { append("""<SegmentURL media="${it.url.toString().xmlEscape()}"/>""") }
            append("</SegmentList></Representation></AdaptationSet>")
        }

        val duration = video.segments.sumOf { it.durationMs } / 1000.0
        append("""<?xml version="1.0" encoding="UTF-8"?>""")
        append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" profiles="urn:mpeg:dash:profile:isoff-main:2011" """)
        append("""type="static" minBufferTime="PT2S" mediaPresentationDuration="PT${duration}S"><Period>""")
        adaptationSet(0, "video", null, video)
        audios.forEachIndexed { index, (lang, playlist) -> adaptationSet(index + 1, "audio", lang, playlist) }
        append("</Period></MPD>")
    }

    private fun String.xmlEscape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    companion object {
        private const val REFERER_PARAM = "dash_referer"
        private const val MANIFEST_PARAM = "dash_manifest"
        private const val AUDIO_PARAM = "dash_audio"
        private val PARAMS = listOf(REFERER_PARAM, MANIFEST_PARAM, AUDIO_PARAM)

        private val INIT_REGEX = Regex("""#EXT-X-MAP:URI="([^"]+)"""")
        private val SEGMENT_REGEX = Regex("""#EXTINF:([\d.]+)[^\n]*\n(?:#[^\n]*\n)*([^#\s]\S*)""")
        private val DASH_TYPE = "application/dash+xml".toMediaType()
    }
}
