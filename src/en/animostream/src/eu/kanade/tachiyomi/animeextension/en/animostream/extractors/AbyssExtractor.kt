package eu.kanade.tachiyomi.animeextension.en.animostream.extractors

import android.util.Base64
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Abyss player. Its page holds `datas`, a base64 JSON whose `media` field is AES-CTR encrypted
 * with a key derived from `user_id:slug:md5_id`. MP4 sources are served from `/sora/` urls whose
 * token is the source path encrypted with a key derived from the file size.
 */
class AbyssExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, referer: String): List<Video> {
        val playerUrl = playerUrl(url)
        val pageHeaders = headers.newBuilder().set("Referer", referer).build()
        val document = client.get(playerUrl, pageHeaders).use { it.asJsoup() }

        val datas = document.select("script").firstNotNullOfOrNull { DATAS_REGEX.find(it.data()) }
            ?.groupValues?.get(1)
            ?: return emptyList()
        // Latin-1 keeps the encrypted bytes of `media` one char per byte.
        val payload = Base64.decode(datas, Base64.DEFAULT).toString(Charsets.ISO_8859_1).parseAs<AbyssDatas>()
        val slug = payload.slug
        val md5Id = payload.md5Id.toString()

        val media = when (val element = payload.media) {
            is JsonObject -> element.parseAs<AbyssMedia>()
            is JsonPrimitive -> element.contentOrNull?.let { decryptMedia(it, "${payload.userId}:$slug:$md5Id") }
            else -> null
        } ?: return emptyList()

        val subtitles = (media.subtitles ?: media.tracks ?: payload.subtitles ?: payload.config?.subtitles)
            ?.mapNotNull { it.toTrack() }
            .orEmpty()

        val streamHeaders = headers.newBuilder().set("Referer", document.location()).build()
        return media.hls?.let { hlsVideos(it, streamHeaders, subtitles) }.orEmpty() +
            media.mp4?.let { mp4Videos(it, slug, md5Id, streamHeaders, subtitles) }.orEmpty()
    }

    private fun playerUrl(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val id = httpUrl.queryParameter("v")
            ?: httpUrl.pathSegments.lastOrNull { it.isNotEmpty() && it != "embed" }
            ?: return url
        // The bare abyssplayer.com host is unreachable from some networks; the player host serves the same page.
        return if (ID_REGEX.matches(id)) "https://player.abyssplayer.com/$id" else url
    }

    private fun hlsVideos(hls: JsonObject, headers: Headers, subtitles: List<Track>): List<Video> {
        val label = hls.text("label")
        val sources = hls.text("file", "url", "master", "src", "source")?.let { listOf(it to label) }
            ?: (hls["sources"] as? JsonArray)?.mapNotNull { element ->
                val source = element as? JsonObject ?: return@mapNotNull null
                source.text("file", "url", "src")?.let { it to (source.text("label") ?: label) }
            }
            ?: return emptyList()

        return sources.flatMap { (playlistUrl, sourceLabel) ->
            val name = sourceLabel?.let { "Abyss - $it" } ?: "Abyss"
            runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = playlistUrl,
                    referer = headers["Referer"]!!,
                    masterHeaders = headers,
                    videoHeaders = headers,
                    videoNameGen = { quality -> "$name ($quality)" },
                    subtitleList = subtitles,
                )
            }.getOrNull()?.ifEmpty { null }
                ?: listOf(Video(videoUrl = playlistUrl, videoTitle = "$name (Auto)", headers = headers, subtitleTracks = subtitles))
        }
    }

    private fun mp4Videos(mp4: AbyssMp4, slug: String, md5Id: String, headers: Headers, subtitles: List<Track>): List<Video> = mp4.sources
        .sortedByDescending { it.size ?: 0L }
        .mapNotNull { source ->
            val videoUrl = source.file?.ifEmpty { null }
                ?: source.directUrl()
                ?: source.soraUrl(slug, md5Id, mp4.domains)
                ?: return@mapNotNull null
            Video(
                videoUrl = videoUrl,
                videoTitle = "Abyss - ${source.label ?: "Video"}",
                headers = headers,
                subtitleTracks = subtitles,
            )
        }

    /** A `url` + `path` pair, except on the segment hosts, which only serve the `/sora/` urls. */
    private fun AbyssMp4Source.directUrl(): String? {
        if (url.isNullOrEmpty() || path.isNullOrEmpty() || "sssrr.org" in url) return null
        return "${url.trimEnd('/')}/${path.trimStart('/')}"
    }

    private fun AbyssMp4Source.soraUrl(slug: String, md5Id: String, domains: List<String>): String? {
        val size = size ?: return null
        val resId = resId ?: return null
        val sub = sub?.ifEmpty { null } ?: return null
        val domain = domains.firstOrNull { sub in it } ?: return null
        val encrypted = aesCtr("/mp4/$md5Id/$resId/$size?v=$slug".toByteArray(), size.toString())
        val token = Base64.encodeToString(encrypted, Base64.NO_WRAP).trimEnd('=')
            .let { Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP).trimEnd('=') }
        val origin = if (domain.startsWith("http")) domain.trimEnd('/') else "https://$domain"
        return "$origin/sora/$size/$token"
    }

    private fun decryptMedia(encrypted: String, seed: String): AbyssMedia {
        val bytes = ByteArray(encrypted.length) { encrypted[it].code.toByte() }
        return aesCtr(bytes, seed).toString(Charsets.UTF_8).parseAs<AbyssMedia>()
    }

    private fun aesCtr(data: ByteArray, seed: String): ByteArray {
        val key = deriveKey(seed)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(0, 16)))
        return cipher.doFinal(data)
    }

    /** The md5 hex digest of the seed, where an all-digit seed is hashed as digit values instead of chars. */
    private fun deriveKey(seed: String): ByteArray {
        val digits = seed.replaceFirst(".", "").replace(":", "").replace("-", "")
        val source = if (digits.isNotEmpty() && digits.all(Char::isDigit)) {
            ByteArray(seed.length) { i -> seed[i].let { if (it.isDigit()) it.digitToInt().toByte() else it.code.toByte() } }
        } else {
            seed.toByteArray()
        }
        return MessageDigest.getInstance("MD5").digest(source)
            .joinToString("") { "%02x".format(it) }
            .toByteArray()
    }

    private fun JsonObject.text(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
    }

    companion object {
        private val DATAS_REGEX = Regex("""(?:const|var|let)\s+datas\s*=\s*"([^"]+)"""")
        private val ID_REGEX = Regex("""[\w-]+""")
    }
}
