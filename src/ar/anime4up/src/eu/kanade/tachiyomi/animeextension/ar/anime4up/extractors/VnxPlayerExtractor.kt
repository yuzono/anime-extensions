package eu.kanade.tachiyomi.animeextension.ar.anime4up.extractors

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient

/** The site's own servers: a JW Player page with one HLS stream and external subtitles. */
class VnxPlayerExtractor(private val client: OkHttpClient, private val headers: Headers) {
    suspend fun videosFromUrl(url: String, name: String): List<Video> {
        // The stream url carries a token, so never reuse a cached page
        val script = client.get(url, headers, CacheControl.FORCE_NETWORK).useAsJsoup()
            .selectFirst("script:containsData(streamUrl)")?.data()
            ?: return emptyList()
        val streamUrl = STREAM_URL_REGEX.find(script)?.groupValues?.get(1)?.parseAs<String>()
            ?.takeIf(String::isNotEmpty)
            ?: return emptyList()
        val subtitles = runCatching {
            TRACKS_REGEX.find(script)?.groupValues?.get(1)
                ?.parseAs<List<VnxTrack>>()
                ?.map { Track(it.file, it.label) }
        }.getOrNull().orEmpty()
        return listOf(Video(videoUrl = streamUrl, videoTitle = name, subtitleTracks = subtitles))
    }

    @Serializable
    class VnxTrack(val file: String, val label: String)

    companion object {
        fun handles(url: String) = "/Anime4up-S" in url

        private val STREAM_URL_REGEX = Regex("""let streamUrl = ("(?:[^"\\]|\\.)*")""")
        private val TRACKS_REGEX = Regex("""const tracks = (\[.*]);""")
    }
}
