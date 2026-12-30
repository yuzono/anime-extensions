package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.decodeHex
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.toByteString
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// uns.bio player ("UPNShare"). Its page resolves the file id in the URL fragment into a turboembed
// player, which asks `/api/stream/tracking` for the streams with the AES-encrypted slug and gets
// them back encrypted in the `x-tracking` response header. EarnVids embeds redirect to a player
// built on the same API.
class UnsExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val playerUrl = resolvePlayer(url.toHttpUrl())?.toHttpUrl() ?: return emptyList()
        return videosFromPlayer(playerUrl, "${prefix}UPNShare")
    }

    suspend fun videosFromEmbed(url: String, serverName: String = "EarnVids"): List<Video> {
        val playerUrl = client.get(url, headers, ensureSuccess = false).use { it.request.url }
        return videosFromPlayer(playerUrl, serverName)
    }

    private suspend fun videosFromPlayer(playerUrl: HttpUrl, serverName: String): List<Video> {
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        val playerHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .build()
        val streams = streamsOf(playerUrl, playerHeaders) ?: return emptyList()

        return listOf("TikTok" to streams.tiktok, "HLS" to streams.hls, "Direct" to streams.direct)
            .mapNotNull { (network, playlist) -> playlist?.takeIf(String::isNotBlank)?.let { network to it } }
            .flatMap { (network, playlist) ->
                runCatching {
                    playlistUtils.extractFromHls(
                        playlist,
                        referer = "$origin/",
                        masterHeaders = playerHeaders,
                        videoHeaders = playerHeaders,
                        videoNameGen = { quality -> "$serverName $network - $quality" },
                    )
                }.getOrDefault(emptyList())
            }
    }

    private suspend fun resolvePlayer(shareUrl: HttpUrl): String? {
        val fileId = shareUrl.fragment?.substringBefore("&")?.takeIf(String::isNotEmpty) ?: return null
        val resolveUrl = "https://${shareUrl.host}/api/public/resolve".toHttpUrl().newBuilder()
            .addQueryParameter("file1", fileId)
            .addQueryParameter("host", shareUrl.host)
            .build()
        val resolveHeaders = headers.newBuilder()
            .set("Referer", "https://${shareUrl.host}/")
            .build()
        // A deleted file answers 404, which only means this mirror has nothing to play.
        return client.get(resolveUrl, resolveHeaders, ensureSuccess = false).use { response ->
            if (response.isSuccessful) response.parseAs<Resolution>().url else null
        }
    }

    private suspend fun streamsOf(playerUrl: HttpUrl, playerHeaders: Headers): Streams? {
        val slug = playerUrl.pathSegments.lastOrNull()?.takeIf(String::isNotEmpty) ?: return null
        val host = playerUrl.host
        val encryptedSlug = cipher(Cipher.ENCRYPT_MODE, host).doFinal(slug.toByteArray()).toByteString().hex()
        val trackingUrl = "https://$host/api/stream/tracking".toHttpUrl().newBuilder()
            .addQueryParameter("c", encryptedSlug)
            .build()
        val encrypted = client.get(trackingUrl, playerHeaders, ensureSuccess = false).use { it.header("x-tracking") }
            ?: return null
        val payload = String(cipher(Cipher.DECRYPT_MODE, host).doFinal(encrypted.decodeHex()), Charsets.UTF_8)
        return payload.parseAs<TrackingPayload>().stream
    }

    private fun cipher(mode: Int, host: String): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
        val iv = (IV_PREFIX + host.toByteArray().toByteString().hex()).take(32).padEnd(32, '0')
        init(mode, SecretKeySpec(KEY.decodeHex(), "AES"), IvParameterSpec(iv.decodeHex()))
    }

    @Serializable
    private class Resolution(val url: String? = null)

    @Serializable
    private class TrackingPayload(val stream: Streams? = null)

    @Serializable
    private class Streams(
        val tiktok: String? = null,
        val hls: String? = null,
        val direct: String? = null,
    )

    companion object {
        // The player derives both from the code points of fixed symbols; the date it appends to the
        // key falls past the 32 hex digits it keeps, so the key never changes.
        private const val KEY = "1d54a1d53c1d56e1d6811d53c1d6831d"
        private const val IV_PREFIX = "1f5101f5dd1f5111f6aa1f6e126a1"
    }
}
