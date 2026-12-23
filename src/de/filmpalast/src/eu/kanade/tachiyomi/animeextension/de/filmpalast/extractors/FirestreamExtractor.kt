package eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient

class FirestreamExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String): List<Video> {
        // The page's token can be redeemed only once, so it must not come from the cache.
        val response = client.get(url, headers, CacheControl.FORCE_NETWORK)
        val embedUrl = response.request.url
        val document = response.useAsJsoup()

        val id = embedUrl.pathSegments.lastOrNull { it.isNotEmpty() } ?: return emptyList()
        val blob = document.selectFirst("script#token-blob")?.data()?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return emptyList()
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val referer = embedUrl.toString()

        val apiHeaders = headers.newBuilder()
            .set("Referer", referer)
            .set("Origin", origin)
            .build()
        val playback = client.post("$origin/api/videos/$id/resolve", apiHeaders, ResolveRequest(blob).toJsonRequestBody())
            .parseAs<ResolveResponse>()

        val subtitles = document.selectFirst("script#video-data")?.data()
            ?.parseAs<VideoData>()
            ?.video?.subtitles.orEmpty()
            .map { Track(embedUrl.resolve(it.url)?.toString() ?: it.url, it.label) }

        val videoHeaders = headers.newBuilder().set("Referer", referer).build()
        fun mp4(path: String?, quality: String) = path?.let {
            Video(
                videoUrl = embedUrl.resolve(it)?.toString() ?: return@let null,
                videoTitle = "Firestream - $quality",
                headers = videoHeaders,
                subtitleTracks = subtitles,
            )
        }

        return if (playback.playbackFormat == "hls") {
            listOfNotNull(playback.signedVideoUrl, playback.signedVideoSdUrl).mapNotNull(embedUrl::resolve).flatMap { playlistUrl ->
                playlistUtils.extractFromHls(
                    playlistUrl.toString(),
                    referer = referer,
                    subtitleList = subtitles,
                    videoNameGen = { "Firestream - $it" },
                )
            }
        } else {
            listOfNotNull(
                mp4(playback.signedVideoMp4Url ?: playback.signedVideoUrl, "HD"),
                mp4(playback.signedVideoSdMp4Url ?: playback.signedVideoSdUrl, "SD"),
            )
        }
    }

    @Serializable
    private class ResolveRequest(private val blob: String)

    @Serializable
    private class ResolveResponse(
        val playbackFormat: String? = null,
        val signedVideoUrl: String? = null,
        val signedVideoSdUrl: String? = null,
        val signedVideoMp4Url: String? = null,
        val signedVideoSdMp4Url: String? = null,
    )

    @Serializable
    private class VideoData(val video: VideoInfo? = null)

    @Serializable
    private class VideoInfo(val subtitles: List<Subtitle>? = null)

    @Serializable
    private class Subtitle(val url: String, val label: String)
}
