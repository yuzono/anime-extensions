package aniyomi.lib.abyssextractor

import android.util.Base64
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException

/**
 * Abyss (formerly Hydrax) player: abyssplayer.com, playhydrax.com, short.icu and their mirrors.
 * Its page holds `datas`, a base64 JSON whose `media` field is AES-CTR encrypted with a key derived
 * from `user_id:slug:md5_id`. Use [isAbyssHost] to recognise its embed urls.
 */
class AbyssExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    // PlaylistUtils lists any response without variants as a video, error pages included,
    // so the response it parses is checked on its own client
    private val playlistUtils by lazy {
        val playlistClient = client.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val isPlaylist = response.isSuccessful &&
                response.peekBody(PLAYLIST_PEEK_BYTES).string().trimStart().startsWith("#EXTM3U")
            if (!isPlaylist) {
                response.close()
                throw IOException("Not an HLS playlist (HTTP ${response.code}): ${chain.request().url}")
            }
            response
        }.build()
        PlaylistUtils(playlistClient, headers)
    }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val pageHeaders = headers.newBuilder()
            .set("Referer", url)
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        val response = client.get(normalizeUrl(url), pageHeaders)
        val playerUrl = response.request.url.toString()
        val html = response.use { it.body.string() }

        val streamHeaders = headers.newBuilder().set("Referer", playerUrl).build()
        val datas = DATAS_REGEX.find(html)?.groupValues?.get(1)?.let(::decodeDatas)
        if (datas != null) {
            val media = when (val raw = datas.media) {
                is JsonObject -> runCatching { raw.parseAs<MediaDto>() }.getOrNull()
                is JsonPrimitive -> raw.contentOrNull?.let { decryptMedia(it, datas) }
                else -> null
            }
            if (media != null) {
                val subtitles = (media.subtitles ?: media.tracks).orEmpty()
                    .mapNotNull { it.toTrack(playerUrl) }
                return media.toVideos(datas, playerUrl, streamHeaders, subtitles, prefix)
            }
        }

        return listOfNotNull(
            legacyVideoUrl(html)?.let {
                Video(videoUrl = it, videoTitle = "${prefix}Abyss - Video", headers = streamHeaders)
            },
        )
    }

    // Short links and old mirrors all serve the same player under `?v=<id>`
    private fun normalizeUrl(url: String): String {
        val httpUrl = url.toHttpUrl()
        if (NORMALIZED_HOSTS.none { httpUrl.host == it || httpUrl.host.endsWith(".$it") }) return url
        val id = httpUrl.queryParameter("v")
            ?: httpUrl.pathSegments.lastOrNull { it.isNotEmpty() }
            ?: return url
        if (!ID_REGEX.matches(id)) return url
        // The player subdomains answer where the apex domain and short.icu fail TLS (SNI blocking)
        val host = if (httpUrl.host.endsWith(".abyssplayer.com")) httpUrl.host else PLAYER_HOST
        return "https://$host/?v=$id"
    }

    private fun decodeDatas(encoded: String): DatasDto? {
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        // Latin-1 keeps the encrypted media string byte-for-byte
        return runCatching { bytes.toString(Charsets.ISO_8859_1).parseAs<DatasDto>() }.getOrNull()
    }

    private fun decryptMedia(media: String, datas: DatasDto): MediaDto? {
        val userId = datas.userId?.content ?: return null
        val md5Id = datas.md5Id?.content ?: return null
        val slug = datas.slug ?: return null
        val bytes = ByteArray(media.length) { media[it].code.toByte() }
        val decrypted = aesCtr(bytes, "$userId:$slug:$md5Id") ?: return null
        return runCatching { decrypted.toString(Charsets.UTF_8).parseAs<MediaDto>() }.getOrNull()
    }

    private suspend fun MediaDto.toVideos(
        datas: DatasDto,
        playerUrl: String,
        streamHeaders: Headers,
        subtitles: List<Track>,
        prefix: String,
    ): List<Video> {
        val videos = mutableListOf<Video>()
        // Besides playlists, hls.sources lists raw files: one AAC file per audio language and video-only TS streams
        val (audioSources, otherSources) = hls?.sources.orEmpty().partition { !it.language.isNullOrEmpty() }
        val hlsSources = otherSources.filter { (it.file ?: it.url)?.contains(".m3u8") == true }
        val audioTracks = audioSources.mapNotNull { source ->
            val audioUrl = (source.url ?: source.file)?.let { resolveUrl(playerUrl, it) } ?: return@mapNotNull null
            Track(audioUrl, languageName(source.language!!))
        }

        // A failing playlist must not hide the MP4 sources; its error is reported only if nothing else plays
        var hlsError: Throwable? = null
        hls?.let { hls ->
            val label = hls.label?.takeIf { it.isNotEmpty() }
            val playlists = listOfNotNull((hls.file ?: hls.url)?.let { it to label }) +
                hlsSources.mapNotNull { source ->
                    (source.file ?: source.url)?.let { it to (source.label ?: "Video") }
                }
            playlists.forEach { (rawUrl, playlistLabel) ->
                val playlistUrl = resolveUrl(playerUrl, rawUrl) ?: return@forEach
                val name = if (playlistLabel != null) "${prefix}Abyss - $playlistLabel" else "${prefix}Abyss"
                try {
                    videos += withContext(Dispatchers.IO) {
                        playlistUtils.extractFromHls(
                            playlistUrl = playlistUrl,
                            referer = playerUrl,
                            masterHeaders = streamHeaders,
                            videoHeaders = streamHeaders,
                            videoNameGen = { quality -> "$name ($quality)" },
                            subtitleList = subtitles,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    hlsError = hlsError ?: e
                }
            }
        }

        mp4?.let { mp4 ->
            mp4.sources.sortedByDescending { it.size?.content?.toLongOrNull() ?: 0L }.forEach { source ->
                val label = listOfNotNull(source.label ?: "Video", source.codec?.takeIf { it.isNotEmpty() }).joinToString(" ")
                val videoUrl = source.file?.let { resolveUrl(playerUrl, it) }
                    ?.toHttpUrl()?.newBuilder()?.addQueryParameter("ext", ".mp4")?.build()?.toString()
                    ?: source.directUrl()
                    ?: source.soraUrl(mp4.domains, datas)
                    ?: return@forEach
                val kind = if (videoUrl.contains("/sora/")) "Sora" else "MP4"
                videos += Video(
                    videoUrl = videoUrl,
                    videoTitle = "${prefix}Abyss - $label ($kind)",
                    resolution = RESOLUTION_REGEX.find(label)?.groupValues?.get(1)?.toIntOrNull(),
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                    audioTracks = audioTracks,
                )
            }
        }

        hlsError?.let { if (videos.isEmpty()) throw it }
        return videos
    }

    private fun resolveUrl(base: String, url: String): String? = url.takeIf { it.isNotEmpty() }?.let { base.toHttpUrl().resolve(it)?.toString() }

    // url + path is a direct file, except on the segmented watch hosts
    private fun Mp4SourceDto.directUrl(): String? {
        val base = url?.takeIf { it.isNotEmpty() && !it.contains("sssrr.org") } ?: return null
        val path = path?.takeIf { it.isNotEmpty() } ?: return null
        return "${base.trimEnd('/')}/${path.trimStart('/')}"
    }

    private fun Mp4SourceDto.soraUrl(domains: List<String>, datas: DatasDto): String? {
        val size = size?.content?.takeIf { it.isNotEmpty() } ?: return null
        val resId = resId?.content?.takeIf { it.isNotEmpty() } ?: return null
        val sub = sub?.takeIf { it.isNotEmpty() } ?: return null
        val md5Id = datas.md5Id?.content ?: return null
        val domain = domains.firstOrNull { it.contains(sub) } ?: return null

        val path = "/mp4/$md5Id/$resId/$size?v=${datas.slug}"
        val encrypted = aesCtr(path.toByteArray(), size) ?: return null
        val first = Base64.encodeToString(encrypted, Base64.NO_WRAP).replace("=", "")
        val token = Base64.encodeToString(first.toByteArray(), Base64.NO_WRAP).replace("=", "")
        val origin = if (domain.startsWith("http")) domain.trimEnd('/') else "https://$domain"
        return "$origin/sora/$size/$token"
    }

    private fun languageName(code: String): String = LANGUAGES[code.lowercase()] ?: code.uppercase()

    private fun SubtitleDto.toTrack(playerUrl: String): Track? {
        val trackUrl = (src ?: file ?: url)?.let { resolveUrl(playerUrl, it) } ?: return null
        return Track(trackUrl, (label ?: title)?.takeIf { it.isNotEmpty() } ?: "Sub")
    }

    // The key is the hex MD5 of the seed; a seed of digits and separators hashes the digit values
    private fun deriveKey(seed: String): ByteArray {
        val firstDot = seed.indexOf('.')
        val cleaned = (if (firstDot == -1) seed else seed.removeRange(firstDot, firstDot + 1))
            .replace(":", "")
            .replace("-", "")
        val source = if (cleaned.isNotEmpty() && cleaned.all { it.isDigit() }) {
            ByteArray(seed.length) { i ->
                val ch = seed[i]
                if (ch.isDigit()) ch.digitToInt().toByte() else ch.code.toByte()
            }
        } else {
            seed.toByteArray()
        }
        return MessageDigest.getInstance("MD5").digest(source).toHex().toByteArray()
    }

    private fun aesCtr(data: ByteArray, seed: String): ByteArray? = runCatching {
        val key = deriveKey(seed)
        Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(0, 16)))
        }.doFinal(data)
    }.getOrNull()

    private fun legacyVideoUrl(html: String): String? {
        LEGACY_REGEX.find(html)?.groupValues?.get(1)?.let { encoded ->
            val legacy = runCatching { customDecode(encoded).parseAs<LegacyDto>() }.getOrNull()
            val domain = legacy?.domain?.takeIf { it.isNotEmpty() }
            val id = legacy?.id?.takeIf { it.isNotEmpty() }
            if (domain != null && id != null) return "https://${domain.trim('/')}/$id"
        }
        val domain = DOMAIN_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val id = ID_FIELD_REGEX.find(html)?.groupValues?.get(1) ?: return null
        return "https://${domain.trim('/')}/$id"
    }

    // Base64 over a shuffled alphabet
    private fun customDecode(encoded: String): String {
        val standard = encoded.map { ch ->
            val idx = CUSTOM_ALPHABET.indexOf(ch)
            if (idx in 0 until 64) STANDARD_ALPHABET[idx] else '='
        }.joinToString("")
        return Base64.decode(standard, Base64.DEFAULT).toString(Charsets.UTF_8)
    }

    @Serializable
    private class DatasDto(
        val slug: String? = null,
        @SerialName("md5_id") val md5Id: JsonPrimitive? = null,
        @SerialName("user_id") val userId: JsonPrimitive? = null,
        val media: JsonElement? = null,
    )

    @Serializable
    private class MediaDto(
        val hls: HlsDto? = null,
        val mp4: Mp4Dto? = null,
        val subtitles: List<SubtitleDto>? = null,
        val tracks: List<SubtitleDto>? = null,
    )

    @Serializable
    private class HlsDto(
        val file: String? = null,
        val url: String? = null,
        val label: String? = null,
        val sources: List<HlsSourceDto>? = null,
    )

    @Serializable
    private class HlsSourceDto(
        val file: String? = null,
        val url: String? = null,
        val label: String? = null,
        val language: String? = null,
    )

    @Serializable
    private class Mp4Dto(
        val sources: List<Mp4SourceDto> = emptyList(),
        val domains: List<String> = emptyList(),
    )

    @Serializable
    private class Mp4SourceDto(
        val label: String? = null,
        val size: JsonPrimitive? = null,
        @SerialName("res_id") val resId: JsonPrimitive? = null,
        val sub: String? = null,
        val codec: String? = null,
        val file: String? = null,
        val url: String? = null,
        val path: String? = null,
    )

    @Serializable
    private class SubtitleDto(
        val src: String? = null,
        val file: String? = null,
        val url: String? = null,
        val label: String? = null,
        val title: String? = null,
    )

    @Serializable
    private class LegacyDto(
        val domain: String? = null,
        val id: String? = null,
    )

    companion object {
        fun isAbyssHost(host: String) = ABYSS_HOSTS.any { host == it || host.endsWith(".$it") }

        private val NORMALIZED_HOSTS = listOf("abyssplayer.com", "abysscdn.com", "short.icu", "embedplayabyss.top", "playhydrax.com")
        private val ABYSS_HOSTS = NORMALIZED_HOSTS + "abyss.to"
        private const val PLAYER_HOST = "player.abyssplayer.com"
        private const val CUSTOM_ALPHABET = "RB0fpH8ZEyVLkv7c2i6MAJ5u3IKFDxlS1NTsnGaqmXYdUrtzjwObCgQP94hoeW+/="
        private const val STANDARD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        private val LANGUAGES = mapOf(
            "ben" to "Bengali",
            "eng" to "English",
            "hin" to "Hindi",
            "jpn" to "Japanese",
            "kan" to "Kannada",
            "kor" to "Korean",
            "mal" to "Malayalam",
            "mar" to "Marathi",
            "tam" to "Tamil",
            "tel" to "Telugu",
        )
        private const val PLAYLIST_PEEK_BYTES = 1024L
        private val ID_REGEX = Regex("""[\w-]+""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val DATAS_REGEX = Regex("""(?:const|var)\s+datas\s*=\s*"([^"]+)"""")
        private val LEGACY_REGEX = Regex("""(?<![\w$])[\w$]+='([A-Za-z0-9+/=]{30,})_'""")
        private val DOMAIN_REGEX = Regex("""['"]domain['"]\s*:\s*['"]([^'"]+)['"]""")
        private val ID_FIELD_REGEX = Regex("""['"]id['"]\s*:\s*['"]([^'"]+)['"]""")
    }
}
