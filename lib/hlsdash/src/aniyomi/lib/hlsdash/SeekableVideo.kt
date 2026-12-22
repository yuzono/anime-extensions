package aniyomi.lib.hlsdash

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Returns a video that the app can seek in: fMP4 HLS with separate audio, which its FFmpeg can't resume
 * after a seek, is played as DASH through [HlsDashServer]. Such a video has a loopback url, and its audio
 * tracks are part of the manifest. Any other video keeps its own url.
 *
 * Nothing but the playlist of the video is fetched before it is played.
 *
 * @param client client used for the playlists and segments. The segments get longer timeouts than its own.
 * @param defaultHeaders headers for a video that has none
 * @param audioTracks audio tracks to play the video with, the default one first
 */
suspend fun Video.toSeekable(
    client: OkHttpClient,
    defaultHeaders: Headers,
    audioTracks: List<Track> = this.audioTracks,
): Video {
    if (audioTracks.isEmpty()) return this
    val videoHeaders = headers ?: defaultHeaders
    val dashUrl = try {
        val playlist = client.newCall(GET(videoUrl, videoHeaders)).awaitSuccess().use { it.body.string() }
        if (playlist.isUnencryptedFmp4()) {
            HlsDashServer.register(client.forStreaming(), videoHeaders, videoUrl, audioTracks)
        } else {
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    return Video(
        videoUrl = dashUrl ?: videoUrl,
        videoTitle = videoTitle,
        resolution = resolution,
        headers = videoHeaders,
        subtitleTracks = subtitleTracks,
        audioTracks = if (dashUrl == null) audioTracks else emptyList(),
    )
}

// The server passes the segments on as they are, so the player couldn't decrypt them
private fun String.isUnencryptedFmp4() = "#EXT-X-MAP:" in this &&
    lineSequence().none { it.startsWith("#EXT-X-KEY:") && !it.startsWith("#EXT-X-KEY:METHOD=NONE") }

// Callers may use short timeouts to give up on a dead host, but a slow segment mustn't stop playback
private fun OkHttpClient.forStreaming() = newBuilder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.SECONDS)
    .build()
