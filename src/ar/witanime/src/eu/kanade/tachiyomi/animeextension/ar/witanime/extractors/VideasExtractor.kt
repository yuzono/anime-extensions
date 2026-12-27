package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Videas embeds expose an HLS playlist from `/api/visitor/playback/info/`. */
class VideasExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, title: String): List<Video> {
        val embed = client.get(url, headers).use { it.request.url }
        val embedId = embed.pathSegments.lastOrNull { it.isNotEmpty() && it != "media" } ?: return emptyList()
        val origin = "${embed.scheme}://${embed.host}"
        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", embed.toString())
            .set("Origin", origin)
            .build()

        val info = client.get("$origin/api/visitor/embed/$embedId/", apiHeaders).parseAs<EmbedDto>()
        val assetId = info.items.firstOrNull()?.asset?.uid ?: info.uid ?: return emptyList()
        val playbackToken = info.playbackToken?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val playback = client.post(
            "$origin/api/visitor/playback/info/",
            apiHeaders,
            PlaybackRequest(assetId, playbackToken, info.sessionId).toJsonRequestBody(),
        ).parseAs<PlaybackDto>()
        val playlist = playback.hlsUrl?.url?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val playlistUrl = origin.toHttpUrl().resolve(playlist)?.toString() ?: return emptyList()

        return playlistUtils.extractFromHls(
            playlistUrl,
            referer = embed.toString(),
            videoNameGen = { quality -> "$title - $quality" },
        )
    }

    @Serializable
    private class EmbedDto(
        val uid: String? = null,
        val items: List<EmbedItemDto> = emptyList(),
        @SerialName("playback_token") val playbackToken: String? = null,
        @SerialName("session_id") val sessionId: String? = null,
    )

    @Serializable
    private class EmbedItemDto(
        val asset: AssetDto? = null,
    )

    @Serializable
    private class AssetDto(
        val uid: String? = null,
    )

    @Serializable
    private class PlaybackRequest(
        @SerialName("asset_id") val assetId: String,
        @SerialName("playback_token") val playbackToken: String,
        @SerialName("session_id") val sessionId: String?,
    )

    @Serializable
    private class PlaybackDto(
        @SerialName("hls_url") val hlsUrl: HlsUrlDto? = null,
    )

    @Serializable
    private class HlsUrlDto(
        val url: String? = null,
    )
}
