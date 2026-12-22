package aniyomi.lib.mixdropextractor

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.lib.autoUnpacker
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.net.URLDecoder

class MixDropExtractor(private val client: OkHttpClient) {
    fun videoFromUrl(
        url: String,
        lang: String = "",
        prefix: String = "",
        externalSubs: List<Track> = emptyList(),
        referer: String = DEFAULT_REFERER,
    ): List<Video> {
        val targetUrl = normalizeUrl(url)
        // Refer to the embed's own (normalized) host unless the caller passes a referer
        val effectiveReferer = referer.takeUnless { it.isBlank() || it == DEFAULT_REFERER }
            ?: targetUrl.toHttpUrlOrNull()?.let { "https://${it.host}/" }
            ?: DEFAULT_REFERER
        val headers = Headers.headersOf(
            "Referer",
            effectiveReferer,
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36",
        )
        val doc = runCatching { client.newCall(GET(targetUrl, headers)).execute().asJsoup() }
            .getOrNull() ?: return emptyList()
        val unpacked = doc.selectFirst("script:containsData(eval):containsData(MDCore)")
            ?.data()
            ?.let(::firstPackedCall)
            ?.let(::autoUnpacker)
            // Values may be single-quoted, which stay escaped after unpacking
            ?.replace("\\'", "\"")
            ?: return emptyList()

        val videoUrl = unpacked.substringAfter("Core.wurl=\"", "")
            .substringBefore("\"")
            .takeIf(String::isNotBlank)
            ?.let { if (it.startsWith("//")) "https:$it" else it }
            ?.takeIf { it.toHttpUrlOrNull() != null }
            ?: return emptyList()

        val subs = unpacked.substringAfter("Core.remotesub=\"", "").substringBefore('"')
            .takeIf(String::isNotBlank)
            ?.let { runCatching { listOf(Track(URLDecoder.decode(it, "utf-8"), "sub")) }.getOrNull() }
            ?: emptyList()

        val quality = buildString {
            append("${prefix}MixDrop")
            if (lang.isNotBlank()) append("($lang)")
        }

        return listOf(Video(videoUrl = videoUrl, videoTitle = quality, headers = headers, subtitleTracks = subs + externalSubs))
    }

    fun videosFromUrl(
        url: String,
        lang: String = "",
        prefix: String = "",
        externalSubs: List<Track> = emptyList(),
        referer: String = DEFAULT_REFERER,
    ) = videoFromUrl(url, lang, prefix, externalSubs, referer)
}

private const val DEFAULT_REFERER = "https://mixdrop.ag/"

private val DEAD_MIRROR_REGEX = Regex("""mixdrop\.(co|to|sx|bz|ch|is)\b""")

// mixdrop.co no longer resolves and mixdrop.ch and mixdrop.is are parked, while mixdrop.ag still redirects to
// the live mirror; file pages (/f/) need the embed page (/e/) for the player script
private fun normalizeUrl(url: String): String = url
    .replace(DEAD_MIRROR_REGEX, "mixdrop.ag")
    .replace("/f/", "/e/")

private const val PACKED_START = "eval(function(p,a,c,k,e,"
private const val PACKED_END = ".split('|'),0,{}))"

// The unpacker's payload match is greedy, so a later packed call on the same line would replace
// the player's dictionary: keep only the first call.
private fun firstPackedCall(script: String): String {
    val start = script.indexOf(PACKED_START).takeIf { it >= 0 } ?: return script
    val end = script.indexOf(PACKED_END, start).takeIf { it >= 0 } ?: return script
    return script.substring(start, end + PACKED_END.length)
}
