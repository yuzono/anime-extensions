package eu.kanade.tachiyomi.animeextension.es.cinecalidad.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup

class VimeosExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, prefix: String, pageReferer: String? = null): List<Video> = withContext(Dispatchers.IO) { videosFromUrlIo(url, prefix, pageReferer) }

    private suspend fun videosFromUrlIo(url: String, prefix: String, pageReferer: String?): List<Video> {
        val parsedUrl = url.toHttpUrlOrNull()
        val origin = parsedUrl?.let { "${it.scheme}://${it.host}" } ?: DEFAULT_ORIGIN
        val referer = "$origin/"

        val embedHeaders = headers.newBuilder().apply {
            set("Origin", origin)
            set("Referer", referer)
        }.build()

        val firstHeaders = if (pageReferer == null) embedHeaders else embedHeaders.newBuilder().removeAll("Origin").set("Referer", pageReferer).build()
        var body = client.newCall(GET(url, firstHeaders)).awaitSuccess().bodyString()

        // vimeos makes the browser post a form before it serves the player
        Jsoup.parse(body, url).selectFirst("form#playback")?.let { form ->
            val formBody = FormBody.Builder().apply {
                form.select("input[name]").forEach { add(it.attr("name"), it.attr("value")) }
            }.build()
            val action = form.absUrl("action").ifEmpty { url }
            val postHeaders = embedHeaders.newBuilder().set("Referer", url).build()
            body = client.newCall(POST(action, postHeaders, formBody)).awaitSuccess().bodyString()
        }

        var playlistUrl: String? = null
        var playbackCredential: String? = null
        val subtitleAccumulator = linkedSetOf<Pair<String, String>>()

        fun addSubtitle(label: String?, rawUrl: String) {
            val resolvedUrl = rawUrl.unescapeUrl()
            if (resolvedUrl.isBlank()) return
            val resolvedLabel = label?.takeIf(String::isNotBlank) ?: "Subtitle"
            subtitleAccumulator.add(resolvedLabel to resolvedUrl)
        }

        CONFIG_REGEX.find(body)?.groupValues?.getOrNull(1)?.let { configText ->
            val configJson = runCatching { configText.parseAs<JsonElement>().jsonObject }.getOrNull()
            configJson?.get("file")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let {
                playlistUrl = it.unescapeUrl()
            }
            configJson?.get("subtitle")?.jsonPrimitive?.contentOrNull?.let { subtitleRaw ->
                SUBTITLE_REGEX.findAll(subtitleRaw).forEach { match ->
                    addSubtitle(match.groupValues[1], match.groupValues[2])
                }
            }
        }

        // Its media requests need the grant's credential in a header
        if (playlistUrl.isNullOrBlank()) {
            PLAYBACK_GRANT_REGEX.find(body)?.groupValues?.getOrNull(1)?.let { grantText ->
                val grantJson = runCatching { grantText.parseAs<JsonElement>().jsonObject }.getOrNull()
                grantJson?.get("url")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let {
                    playlistUrl = it.unescapeUrl()
                    playbackCredential = grantJson["credential"]?.jsonPrimitive?.contentOrNull
                }
            }
        }

        val scriptUnpacked = SCRIPT_REGEX.find(body)?.value?.let { script ->
            JsUnpacker.unpackAndCombine(script) ?: manualUnpack(script) ?: script
        }

        if (playlistUrl.isNullOrBlank()) {
            playlistUrl = scriptUnpacked?.let { unpacked ->
                M3U8_REGEX.find(unpacked)?.value?.unescapeUrl()
            }
        }

        scriptUnpacked?.let { unpacked ->
            SUBTITLE_REGEX.findAll(unpacked).forEach { match ->
                addSubtitle(match.groupValues[1], match.groupValues[2])
            }
        }

        val subtitleList = playlistUtils.fixSubtitles(
            subtitleAccumulator.map { (label, subUrl) -> Track(subUrl, label) },
        )

        if (playlistUrl.isNullOrBlank()) android.util.Log.d("VimeosExtractor", "no playlist for $url body=${body.take(400)}")

        val resolvedPlaylistUrl = playlistUrl ?: return emptyList()

        val videoNameGen: (String) -> String = { quality ->
            val label = when {
                quality.equals("Video", ignoreCase = true) || quality.isBlank() -> "HLS"
                quality.all(Char::isDigit) -> "${quality}p"
                else -> quality
            }
            if (prefix.isBlank()) label else "$prefix - $label"
        }

        val credential = playbackCredential
        if (credential.isNullOrBlank()) {
            return playlistUtils.extractFromHls(
                playlistUrl = resolvedPlaylistUrl,
                referer = referer,
                videoNameGen = videoNameGen,
                subtitleList = subtitleList,
            )
        }

        val mediaHeaders = playlistUtils.generateMasterHeaders(headers, referer).newBuilder()
            .set(PLAYBACK_HEADER, credential)
            .build()
        return playlistUtils.extractFromHls(
            playlistUrl = resolvedPlaylistUrl,
            referer = referer,
            masterHeaders = mediaHeaders,
            videoHeaders = mediaHeaders,
            videoNameGen = videoNameGen,
            subtitleList = subtitleList,
        )
    }

    private fun String.unescapeUrl(): String = replace("\\/", "/").replace("&amp;", "&")

    private fun manualUnpack(script: String): String? {
        var current = script
        var decoded = false

        repeat(MAX_UNPACK_ITERATIONS) {
            val match = PACKER_REGEX.find(current) ?: return@repeat

            val payload = match.groupValues.getOrNull(1)?.unescapePackerString() ?: return@repeat
            val base = match.groupValues.getOrNull(2)?.toIntOrNull() ?: return@repeat
            val count = match.groupValues.getOrNull(3)?.toIntOrNull() ?: return@repeat
            val dictionaryRaw = match.groupValues.getOrNull(4) ?: return@repeat
            val dictionary = if (dictionaryRaw.isEmpty()) emptyList() else dictionaryRaw.split("|")

            var result = payload
            for (index in count - 1 downTo 0) {
                val replacement = dictionary.getOrNull(index) ?: continue
                if (replacement.isEmpty()) continue

                val token = index.toPackerToken(base)
                if (token.isEmpty()) continue

                val regex = Regex("\\b" + Regex.escape(token) + "\\b")
                result = result.replace(regex, replacement)
            }

            current = result
            decoded = true
        }

        return if (decoded) current else null
    }

    private fun Int.toPackerToken(radix: Int): String {
        if (radix !in 2..PACKER_ALPHABET.length) return ""
        if (this == 0) return PACKER_ALPHABET.first().toString()

        var value = this
        val builder = StringBuilder()

        while (value > 0) {
            val digit = value % radix
            builder.append(PACKER_ALPHABET[digit])
            value /= radix
        }

        return builder.reverse().toString()
    }

    private fun String.unescapePackerString(): String = replace("\\\\", "\\")
        .replace("\\'", "'")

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
        private const val DEFAULT_ORIGIN = "https://vimeos.net"

        private const val MAX_UNPACK_ITERATIONS = 3
        private const val PACKER_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

        private val CONFIG_REGEX = Regex(
            pattern = """<script\s+id=['"]config['"][^>]*>(\{[\s\S]*?\})</script>""",
            options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val SCRIPT_REGEX = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]*?\.split('\|')\)\)""")
        private val PACKER_REGEX = Regex(
            pattern = """eval\(function\(p,a,c,k,e,d\)\{[\s\S]*?\}\('([^']*)',(\\d+),(\\d+),'([^']*)'\.split\('\|'\)\)""",
            options = setOf(RegexOption.DOT_MATCHES_ALL),
        )
        private const val PLAYBACK_HEADER = "X-XVS-Playback"
        private val PLAYBACK_GRANT_REGEX = Regex("""(?:XVSPlaybackGuard\.create\(|"pgRuntimeGrant"\s*:\s*)(\{[^\}]*\})""")
        private val M3U8_REGEX = Regex("""https?://[^\s'"]+\.m3u8[^\s'"]*""")
        private val SUBTITLE_REGEX = Regex("""\[(.+?)](https?://[^\s'"]+)""")
    }
}
