package eu.kanade.tachiyomi.animeextension.es.cinecalidad.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup

class VimeosExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, referer: String, prefix: String): List<Video> {
        val embedUrl = url.toHttpUrl()
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val playerReferer = "$origin/"

        val embedHeaders = headers.newBuilder().set("Referer", referer).build()
        var body = client.get(embedUrl, embedHeaders, CacheControl.FORCE_NETWORK).bodyString()

        // The embed makes the browser post a one-time challenge before it serves the player.
        Jsoup.parse(body, url).selectFirst("form#playback")?.let { form ->
            val formBody = FormBody.Builder().apply {
                form.select("input[name]").forEach { add(it.attr("name"), it.attr("value")) }
            }.build()
            val postHeaders = headers.newBuilder()
                .set("Origin", origin)
                .set("Referer", url)
                .build()
            body = client.post(form.absUrl("action").ifEmpty { url }, postHeaders, formBody).bodyString()
        }

        val videoNameGen = { quality: String -> "$prefix - $quality" }

        // The playlist and its segments need the grant's credential in a header.
        PLAYBACK_GRANT_REGEX.find(body)?.groupValues?.get(1)?.parseAs<PlaybackGrant>()?.let { grant ->
            val mediaHeaders = playlistUtils.generateMasterHeaders(headers, playerReferer).newBuilder().apply {
                grant.credential?.let { set(PLAYBACK_HEADER, it) }
            }.build()
            return playlistUtils.extractFromHls(
                playlistUrl = grant.url,
                referer = playerReferer,
                masterHeaders = mediaHeaders,
                videoHeaders = mediaHeaders,
                videoNameGen = videoNameGen,
            )
        }

        // Older embeds hide the playlist url in a packed script.
        val playlistUrl = JsUnpacker.unpackAndCombine(body)
            ?.let { M3U8_REGEX.find(it)?.value }
            ?: return emptyList()
        return playlistUtils.extractFromHls(
            playlistUrl = playlistUrl,
            referer = playerReferer,
            videoNameGen = videoNameGen,
        )
    }

    @Serializable
    private class PlaybackGrant(
        val url: String,
        val credential: String? = null,
    )

    /**
     * Plays vimeos streams through the stream proxy, which fetches playlists without the player's
     * Range header: with one, vimeos leaves the access tokens off the segment urls.
     */
    object VimeosStream : StreamInterceptor {
        override fun handles(url: HttpUrl) = url.encodedPath.startsWith("/hls2/") &&
            (url.host.endsWith(".vimeos.zip") || url.host.endsWith(".vimeos.net"))

        override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
    }

    companion object {
        private const val PLAYBACK_HEADER = "X-XVS-Playback"
        private val PLAYBACK_GRANT_REGEX = Regex("""XVSPlaybackGuard\.create\((\{[^\}]*\})\)""")
        private val M3U8_REGEX = Regex("""https?://[^\s'"]+\.m3u8[^\s'"]*""")
    }
}
