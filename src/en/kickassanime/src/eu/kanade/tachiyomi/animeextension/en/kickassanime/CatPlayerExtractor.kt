package eu.kanade.tachiyomi.animeextension.en.kickassanime

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Extracts the streams of the site's "cat-player" (VidStreaming, CatStream, BirdStream).
 *
 * The player page is an Astro island whose `props` attribute holds the manifest (HLS or DASH) and the
 * subtitle tracks, each value serialized as `[type, value]`.
 */
class CatPlayerExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    suspend fun videosFromUrl(url: String, name: String): List<Video> {
        val playerUrl = url.toHttpUrl()
        val document = client.get(playerUrl, headers).asJsoup()
        val props = document.selectFirst("astro-island[props*=manifest]")
            ?.attr("props")
            ?.parseAs<JsonObject>()
            ?: return emptyList()

        val manifest = props["manifest"]?.astroValue()?.stringOrNull?.let { playerUrl.resolveLink(it) }
            ?: return emptyList()

        // The stream, segment and subtitle hosts all reject requests without the player's Origin/Referer.
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        val videoHeaders = headers.newBuilder()
            .set("Origin", origin)
            .set("Referer", "$origin/")
            .build()

        val subtitles = (props["subtitles"]?.astroValue() as? JsonArray).orEmpty().mapNotNull { element ->
            val subtitle = element.astroValue() as? JsonObject ?: return@mapNotNull null
            val src = subtitle["src"]?.astroValue()?.stringOrNull?.let { playerUrl.resolveLink(it) } ?: return@mapNotNull null
            val label = subtitle["name"]?.astroValue()?.stringOrNull
                ?: subtitle["language"]?.astroValue()?.stringOrNull
                ?: return@mapNotNull null
            Track(src.toString(), label)
        }

        val playlistUtils = PlaylistUtils(client, videoHeaders)
        val videos = if (manifest.encodedPath.endsWith(".mpd")) {
            playlistUtils.extractFromDash(
                manifest.toString(),
                videoNameGen = { quality -> "$name - $quality" },
                mpdHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                subtitleList = subtitles,
            )
        } else {
            playlistUtils.extractFromHls(
                manifest.toString(),
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { quality -> "$name - $quality" },
                subtitleList = subtitles,
            )
        }

        return videos.map {
            Video(
                videoUrl = it.videoUrl,
                videoTitle = it.videoTitle,
                resolution = it.resolution,
                bitrate = it.bitrate,
                headers = videoHeaders,
                subtitleTracks = it.subtitleTracks,
                audioTracks = it.audioTracks,
            )
        }
    }

    /** Unwraps an Astro prop, serialized as `[type, value]`. */
    private fun JsonElement.astroValue(): JsonElement? = (this as? JsonArray)?.getOrNull(1)?.takeUnless { it is JsonNull }

    /** Resolves protocol-relative and malformed (`https:////host/…`) urls; OkHttp skips the extra slashes. Always HTTPS. */
    private fun HttpUrl.resolveLink(link: String): HttpUrl? = resolve(link.trim())?.newBuilder()?.scheme("https")?.build()
}
