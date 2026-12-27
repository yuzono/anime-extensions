package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import kotlin.random.Random

/** Resolves videa.hu player pages through the signed `/player/xml` endpoint. */
class VideaExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun videosFromUrl(url: String, title: String): List<Video> {
        var currentUrl = url
        repeat(MAX_REDIRECTS) {
            val page = videosFromPlayer(currentUrl, title)
            currentUrl = page.redirect ?: return page.videos
        }
        return emptyList()
    }

    private suspend fun videosFromPlayer(url: String, title: String): PlayerPage {
        val pageHeaders = headers.newBuilder().set("Referer", url).build()
        val page = client.get(url, pageHeaders).use { it.body.string() }
        val playerUrl = when {
            "/player" in url -> url
            else -> IFRAME_REGEX.find(page)?.groupValues?.get(1)?.let { src ->
                url.toHttpUrl().resolve(src)?.toString()
            } ?: return PlayerPage()
        }
        val playerPage = if (playerUrl == url) page else client.get(playerUrl, pageHeaders).use { it.body.string() }
        val nonce = NONCE_REGEX.find(playerPage)?.groupValues?.get(1) ?: return PlayerPage()
        if (nonce.length < NONCE_LENGTH) return PlayerPage()
        val token = tokenFromNonce(nonce)
        val seed = buildString(SEED_LENGTH) {
            repeat(SEED_LENGTH) { append(SEED_CHARS[Random.nextInt(SEED_CHARS.length)]) }
        }
        val playerHttpUrl = playerUrl.toHttpUrl()
        val videoParam = playerHttpUrl.queryParameter("v") ?: playerHttpUrl.queryParameter("f") ?: return PlayerPage()
        val xmlUrl = "$BASE_URL/player/xml".toHttpUrl().newBuilder()
            .addQueryParameter(if (playerHttpUrl.queryParameter("v") != null) "v" else "f", videoParam)
            .addQueryParameter("_s", seed)
            .addQueryParameter("_t", token.take(16))
            .build()

        val xml = client.get(xmlUrl, pageHeaders).use { response ->
            val raw = response.body.bytes()
            if (raw.size >= 5 && raw[0] == '<'.code.toByte()) {
                raw.toString(Charsets.UTF_8)
            } else {
                val xs = response.header("X-Videa-Xs") ?: return PlayerPage()
                rc4(Base64.decode(raw, Base64.DEFAULT), token.drop(16) + seed + xs)
            }
        }

        NOEMBED_REGEX.find(xml)?.groupValues?.get(1)?.takeIf { it.startsWith("http") && it != url }?.let {
            return PlayerPage(redirect = it)
        }

        val document = Jsoup.parse(xml)
        return PlayerPage(
            videos = document.select("video_source").mapNotNull { source ->
                val name = source.attr("name").ifEmpty { return@mapNotNull null }
                val exp = source.attr("exp")
                var videoUrl = source.text().trim()
                if (videoUrl.startsWith("//")) videoUrl = "https:$videoUrl"
                if (videoUrl.toHttpUrlOrNull() == null) return@mapNotNull null
                val hash = document.selectFirst("hash_value_$name")?.text()
                if (!hash.isNullOrEmpty() && exp.isNotEmpty()) {
                    videoUrl = videoUrl.toHttpUrl().newBuilder()
                        .addQueryParameter("md5", hash)
                        .addQueryParameter("expires", exp)
                        .build()
                        .toString()
                }
                Video(
                    videoUrl = videoUrl,
                    videoTitle = "$title - $name",
                    resolution = RESOLUTION_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull(),
                    headers = pageHeaders,
                )
            },
        )
    }

    private class PlayerPage(
        val videos: List<Video> = emptyList(),
        val redirect: String? = null,
    )

    private fun tokenFromNonce(nonce: String): String {
        val left = nonce.take(32)
        val right = nonce.drop(32)
        return buildString(32) {
            for (i in 0 until 32) {
                val index = i - (STATIC_SECRET.indexOf(left[i]) - 31)
                append(right[(index % right.length + right.length) % right.length])
            }
        }
    }

    private fun rc4(data: ByteArray, key: String): String {
        val s = IntArray(256) { it }
        var j = 0
        val keyBytes = key.toByteArray()
        for (i in 0..255) {
            j = (j + s[i] + (keyBytes[i % keyBytes.size].toInt() and 0xFF)) and 0xFF
            s[i] = s[j].also { s[j] = s[i] }
        }
        var i = 0
        j = 0
        val out = ByteArray(data.size)
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            s[i] = s[j].also { s[j] = s[i] }
            out[k] = (data[k].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
        return out.toString(Charsets.UTF_8)
    }

    companion object {
        private const val BASE_URL = "https://videa.hu"
        private const val STATIC_SECRET = "xHb0ZvME5q8CBcoQi6AngerDu3FGO9fkUlwPmLVY_RTzj2hJIS4NasXWKy1td7p"
        private const val SEED_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private const val SEED_LENGTH = 8
        private const val MAX_REDIRECTS = 5
        private const val NONCE_LENGTH = 64
        private val NONCE_REGEX = Regex("""_xt\s*=\s*"([^"]+)"""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src="(/player\?[^"]+)"""")
        private val NOEMBED_REGEX = Regex("""<error[^>]*noembed[^>]*>([^<]+)</error>""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
    }
}
