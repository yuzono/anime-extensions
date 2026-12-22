package eu.kanade.tachiyomi.animeextension.en.anisnatch

import aniyomi.lib.flixcloudextractor.FlixCloudExtractor
import aniyomi.lib.megaplayextractor.MegaPlayExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup

/**
 * Reads the videos of a player page: the site's own player (`const source = {…}`), served on
 * the site or in an iframe, or a MegaPlay or FlixCloud embed.
 */
class PlayerExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val flixCloudExtractor: FlixCloudExtractor,
) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val megaPlayExtractor by lazy { MegaPlayExtractor(client) }

    suspend fun videosFromPlayer(html: String, playerUrl: String, siteUrl: String, name: String): List<Video> {
        if (RATE_LIMITED in html) throw Exception("The site is rate limiting, try again in a moment")
        if (SOURCE_REGEX.containsMatchIn(html)) return videosFromSource(html, playerUrl, siteUrl, name)

        // The page's script opens this one in an iframe, always as the v=2 copy
        FLIXCLOUD_REGEX.find(html)?.let { match ->
            val embedUrl = match.groupValues[1].toHttpUrl().newBuilder().setQueryParameter("v", "2").build()
            return flixCloudExtractor.videosFromUrl(embedUrl.toString(), followEmbedTracks = true) { "$name - $it" }
        }

        val embedUrl = Jsoup.parse(html, playerUrl).selectFirst("iframe[src]")?.absUrl("src")
            ?.takeIf { it.toHttpUrlOrNull() != null }
            ?: return emptyList()
        if (MegaPlayExtractor.isMegaPlayUrl(embedUrl)) {
            return megaPlayExtractor.videosFromUrl(embedUrl, headers, "$siteUrl/") { "$name - $it" }
        }

        val embedHeaders = headers.newBuilder().set("Referer", "$siteUrl/").build()
        val embedHtml = client.get(embedUrl, embedHeaders).body.string()
        if (!SOURCE_REGEX.containsMatchIn(embedHtml)) return emptyList()
        val embed = embedUrl.toHttpUrl()
        return videosFromSource(embedHtml, embedUrl, "${embed.scheme}://${embed.host}", name)
    }

    /** [pageUrl] is the page the source is on; [origin] is its site, which the stream hosts expect as the referer. */
    private suspend fun videosFromSource(html: String, pageUrl: String, origin: String, name: String): List<Video> {
        val page = pageUrl.toHttpUrl()
        fun String.absolute() = page.resolve(this)?.toString()
        val source = SOURCE_REGEX.find(html)!!.groupValues[1]
        val streams = buildList {
            SRC_REGEX.find(source)?.groupValues?.get(1)?.let { add(it.parseAs<PlayerSourceDto>()) }
            SRCS_REGEX.find(source)?.groupValues?.get(1)?.let { addAll(it.parseAs<List<PlayerSourceDto>>()) }
        }.mapNotNull { stream -> stream.url?.takeIf { it.isNotBlank() }?.absolute()?.let { it to stream } }

        val subtitles = SUBTITLES_REGEX.find(source)?.groupValues?.get(1)
            ?.let { runCatching { it.parseAs<List<PlayerSubtitleDto>>() }.getOrNull() }
            .orEmpty()
            .mapNotNull { sub ->
                val url = (sub.file ?: sub.src)?.takeIf { it.isNotBlank() }?.absolute() ?: return@mapNotNull null
                Track(url, sub.label ?: sub.lang ?: "Subtitle")
            }
        val timestamps = SKIPS_REGEX.find(source)?.groupValues?.get(1)
            ?.let { runCatching { it.parseAs<List<PlayerSkipDto>>() }.getOrNull() }
            .orEmpty()
            .filter { it.end > it.start }
            .map { skip ->
                val label = skip.label ?: "Skip"
                val type = when (label.lowercase()) {
                    "intro", "opening" -> ChapterType.Opening
                    "outro", "ending" -> ChapterType.Ending
                    "recap" -> ChapterType.Recap
                    else -> ChapterType.Other
                }
                TimeStamp(skip.start, skip.end, label, type)
            }
        val thumbnails = THUMBNAILS_REGEX.find(source)?.groupValues?.get(1)?.absolute().orEmpty()

        val streamHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()

        return streams.flatMap { (url, stream) ->
            val type = stream.type?.lowercase().orEmpty()
            val format = when {
                "hls" in type || "mpegurl" in type -> "hls"
                "dash" in type -> "dash"
                type.isEmpty() && ".m3u8" in url -> "hls"
                type.isEmpty() && ".mpd" in url -> "dash"
                else -> "mp4"
            }
            val videos = when (format) {
                "hls" -> withContext(Dispatchers.IO) {
                    playlistUtils.extractFromHls(
                        playlistUrl = url,
                        referer = "$origin/",
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        videoNameGen = { "$name - $it" },
                        subtitleList = subtitles,
                    )
                }
                "dash" -> withContext(Dispatchers.IO) {
                    playlistUtils.extractFromDash(
                        mpdUrl = url,
                        videoNameGen = { "$name - $it" },
                        mpdHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        referer = "$origin/",
                        subtitleList = subtitles,
                    )
                }
                else -> listOf(
                    Video(
                        videoUrl = url,
                        videoTitle = "$name - ${stream.label ?: "MP4"}",
                        resolution = stream.label?.let { QUALITY_REGEX.find(it) }?.groupValues?.get(1)?.toIntOrNull(),
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
            videos.map { it.copy(timestamps = timestamps, internalData = thumbnails, initialized = true) }
        }
    }

    companion object {
        private const val RATE_LIMITED = "You are being rate limited"

        private val FLIXCLOUD_REGEX = Regex("""\bstreamURL\s*=\s*'(https://flixcloud\.cc/e/[^']+)'""")
        private val SOURCE_REGEX = Regex("""const\s+source\s*=\s*(\{.*?\})\s*(?:;|,\s*\w+\s*=)""", RegexOption.DOT_MATCHES_ALL)
        private val SRC_REGEX = Regex("""\bsrc:\s*(\{[^\{\}]*\})""")
        private val SRCS_REGEX = Regex("""\bsrcs:\s*(\[[^\]]*\])""")
        private val SUBTITLES_REGEX = Regex("""\bsubtitles:\s*(\[[^\]]*\])""")
        private val SKIPS_REGEX = Regex("""\bskips:\s*(\[[^\]]*\])""")
        private val THUMBNAILS_REGEX = Regex("""\bthumbnails:\s*['"]([^'"]+)['"]""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
    }
}
