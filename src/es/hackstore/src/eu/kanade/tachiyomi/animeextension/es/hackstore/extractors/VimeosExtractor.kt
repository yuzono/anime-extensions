package eu.kanade.tachiyomi.animeextension.es.hackstore.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

class VimeosExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, videoNameGen: (String) -> String): List<Video> {
        val httpUrl = url.toHttpUrl()
        val origin = "${httpUrl.scheme}://${httpUrl.host}"
        val referer = "$origin/"
        val embedHeaders = headers.newBuilder()
            .set("Origin", origin)
            .set("Referer", referer)
            .build()

        var document = client.newCall(GET(url, embedHeaders)).awaitSuccess().useAsJsoup()

        // The embed page first makes the browser post a form, which answers with the player
        document.selectFirst("form#playback")?.let { form ->
            val body = FormBody.Builder().apply {
                form.select("input[name]").forEach { add(it.attr("name"), it.attr("value")) }
            }.build()
            val action = form.absUrl("action").ifEmpty { url }
            val postHeaders = embedHeaders.newBuilder().set("Referer", url).build()
            document = client.newCall(POST(action, postHeaders, body)).awaitSuccess().useAsJsoup()
        }

        val scripts = document.select("script").map { it.data() }

        // Its playlist and segment requests need the grant's credential in a header
        scripts.firstNotNullOfOrNull { GRANT_REGEX.find(it) }?.groupValues?.get(1)?.parseAs<PlaybackGrant>()?.let { grant ->
            val mediaHeaders = playlistUtils.generateMasterHeaders(headers, referer).newBuilder()
                .set(PLAYBACK_HEADER, grant.credential)
                .build()
            return playlistUtils.extractFromHls(
                playlistUrl = grant.url,
                referer = referer,
                masterHeaders = mediaHeaders,
                videoHeaders = mediaHeaders,
                videoNameGen = videoNameGen,
            )
        }

        val playlistUrl = scripts.firstOrNull(JsUnpacker::detect)
            ?.let(JsUnpacker::unpackAndCombine)
            ?.let { M3U8_REGEX.find(it)?.value }
            ?: return emptyList()
        return playlistUtils.extractFromHls(playlistUrl, referer = referer, videoNameGen = videoNameGen)
    }

    @Serializable
    private class PlaybackGrant(val url: String, val credential: String)

    /**
     * Plays vimeos streams through the stream proxy, which fetches playlists without the player's
     * Range header: with one, vimeos leaves the access tokens off the segment urls.
     */
    object Stream : StreamInterceptor {
        override fun handles(url: HttpUrl) = url.encodedPath.startsWith("/hls2/") &&
            (url.host.endsWith(".vimeos.net") || url.host.endsWith(".vimeos.zip"))

        override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
    }

    companion object {
        private const val PLAYBACK_HEADER = "X-XVS-Playback"
        private val GRANT_REGEX = Regex("""XVSPlaybackGuard\.create\((\{[^}]*\})\)""")
        private val M3U8_REGEX = Regex("""https?://[^\s'"]+\.m3u8[^\s'"]*""")
    }
}
