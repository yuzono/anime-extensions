package aniyomi.lib.playlistutils

import android.net.Uri
import android.util.Log
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.commonEmptyHeaders
import keiyoushi.utils.parallelMapNotNullBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import kotlin.math.abs

class PlaylistUtils(
    private val client: OkHttpClient,
    // Keep the compatibility helper for apps using older OkHttp versions.
    @Suppress("DEPRECATION")
    private val headers: Headers = commonEmptyHeaders,
    private val streamInterceptor: HlsMasterStreamInterceptor? = null,
) {

    // ================================ M3U8 ================================

    /**
     * Extracts videos from a .m3u8 file.
     *
     * @param playlistUrl the URL of the HLS playlist
     * @param referer the referer header value to be sent in the HTTP request (default: "")
     * @param masterHeaders header for the master playlist
     * @param videoHeaders headers for each video
     * @param videoNameGen a function that generates a custom name for each video based on its quality
     *     - The parameter `quality` represents the quality of the video
     *     - Returns the custom name for the video (default: identity function)
     * @param subtitleList a list of subtitle tracks associated with the HLS playlist, will append to subtitles present in the m3u8 playlist (default: empty list)
     * @param audioList a list of audio tracks associated with the HLS playlist, will append to audio tracks present in the m3u8 playlist (default: empty list)
     * @param defaultAudio optional predicate selecting the default audio rendition; marks it `DEFAULT=YES` in filtered master playlists or puts it first in `audioTracks`
     * @return a list of Video objects. When `streamInterceptor` is supplied on [PlaylistUtils] and a variant has `#EXT-X-MEDIA` renditions or master-level tags, `videoUrl` points to a filtered single-variant master playlist served by `streamInterceptor` and those in-manifest renditions stay inside it instead of being split into `audioTracks`/`subtitleTracks`.
     */
    fun extractFromHls(
        playlistUrl: String,
        referer: String = playlistUrl.toDefaultReferer(),
        masterHeaders: Headers,
        videoHeaders: Headers,
        videoNameGen: (String) -> String = { quality -> quality },
        subtitleList: List<Track> = emptyList(),
        audioList: List<Track> = emptyList(),
        toStandardQuality: (String) -> String = { quality ->
            standardQuality(quality)
        },
        defaultAudio: ((Track) -> Boolean)? = null,
    ): List<Video> = extractFromHls(
        playlistUrl,
        referer,
        { _, _ -> masterHeaders },
        { _, _, _ -> videoHeaders },
        videoNameGen,
        subtitleList,
        audioList,
        toStandardQuality,
        defaultAudio,
    )

    /**
     * Extracts videos from a .m3u8 file.
     *
     * @param playlistUrl the URL of the HLS playlist
     * @param referer the referer header value to be sent in the HTTP request (default: "")
     * @param masterHeadersGen a function that generates headers for the master playlist request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - Returns the updated headers for the master playlist request (default: generateMasterHeaders(baseHeaders, referer))
     * @param videoHeadersGen a function that generates headers for each video request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - The third parameter `videoUrl` represents the URL of the video
     *     - Returns the updated headers for the video request (default: generateMasterHeaders(baseHeaders, referer))
     * @param videoNameGen a function that generates a custom name for each video based on its quality
     *     - The parameter `quality` represents the quality of the video
     *     - Returns the custom name for the video (default: identity function)
     * @param subtitleList a list of subtitle tracks associated with the HLS playlist, will append to subtitles present in the m3u8 playlist (default: empty list)
     * @param audioList a list of audio tracks associated with the HLS playlist, will append to audio tracks present in the m3u8 playlist (default: empty list)
     * @param defaultAudio optional predicate selecting the default audio rendition; marks it `DEFAULT=YES` in filtered master playlists or puts it first in `audioTracks`
     * @return a list of Video objects. When `streamInterceptor` is supplied on [PlaylistUtils] and a variant has `#EXT-X-MEDIA` renditions or master-level tags, `videoUrl` points to a filtered single-variant master playlist served by `streamInterceptor` and those in-manifest renditions stay inside it instead of being split into `audioTracks`/`subtitleTracks`.
     */
    @Suppress("DEPRECATION") // Retain the legacy Video ABI for extensions targeting lib 14.
    fun extractFromHls(
        playlistUrl: String,
        referer: String = playlistUrl.toDefaultReferer(),
        masterHeadersGen: (Headers, String) -> Headers = ::generateMasterHeaders,
        videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, referer, _ ->
            generateMasterHeaders(baseHeaders, referer)
        },
        videoNameGen: (String) -> String = { quality -> quality },
        subtitleList: List<Track> = emptyList(),
        audioList: List<Track> = emptyList(),
        toStandardQuality: (String) -> String = { quality ->
            standardQuality(quality)
        },
        defaultAudio: ((Track) -> Boolean)? = null,
    ): List<Video> {
        val masterHeaders = masterHeadersGen(headers, referer)

        val (resolvedPlaylistUrl, masterPlaylist) = client.newCall(GET(playlistUrl, masterHeaders))
            .execute().use { it.request.url.toString() to it.body.string() }

        val variants = parseHlsMasterPlaylist(resolvedPlaylistUrl, masterPlaylist)
            ?: return listOf(
                Video(
                    videoUrl = playlistUrl,
                    videoTitle = videoNameGen("Video"),
                    headers = masterHeaders,
                    subtitleTracks = subtitleList,
                    audioTracks = audioList,
                ),
            )

        /*
         * A master playlist lists its variants after `#EXT-X-STREAM-INF` tags. Template:
         *
         * #EXTM3U
         * #EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=416x234,CODECS="avc1.42e00a,mp4a.40.2"
         * http://example.com/low/index.m3u8
         * #EXT-X-STREAM-INF:BANDWIDTH=240000,RESOLUTION=416x234,CODECS="avc1.42e00a,mp4a.40.2"
         * http://example.com/lo_mid/index.m3u8
         * #EXT-X-STREAM-INF:BANDWIDTH=440000,RESOLUTION=416x234,CODECS="avc1.42e00a,mp4a.40.2"
         * http://example.com/hi_mid/index.m3u8
         * #EXT-X-STREAM-INF:BANDWIDTH=640000,RESOLUTION=640x360,CODECS="avc1.42e00a,mp4a.40.2"
         * http://example.com/high/index.m3u8
         * #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.5"
         * http://example.com/audio/index.m3u8
         *
         * #EXTM3U
         * #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Italian",DEFAULT=YES,AUTOSELECT=YES,FORCED=NO,LANGUAGE="ita",URI="https://vixcloud.co/playlist/274438?type=audio&rendition=ita&token=rE-R01nYsIM8a4NkBowCtQ&expires=1752746791&edge=sc-u13-01"
         * #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=NO,AUTOSELECT=NO,FORCED=NO,LANGUAGE="eng",URI="https://vixcloud.co/playlist/274438?type=audio&rendition=eng&token=rE-R01nYsIM8a4NkBowCtQ&expires=1752746791&edge=sc-u13-01"
         * #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English [CC]",DEFAULT=NO,AUTOSELECT=NO,FORCED=NO,LANGUAGE="eng",URI="https://vixcloud.co/playlist/274438?type=subtitle&rendition=3-eng&token=rE-R01nYsIM8a4NkBowCtQ&expires=1752746791&edge=sc-u13-01"
         * #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",DEFAULT=NO,AUTOSELECT=NO,FORCED=NO,LANGUAGE="eng",URI="https://vixcloud.co/playlist/274438?type=subtitle&rendition=4-eng&token=rE-R01nYsIM8a4NkBowCtQ&expires=1752746791&edge=sc-u13-01"
         * #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Italian",DEFAULT=NO,AUTOSELECT=NO,FORCED=NO,LANGUAGE="ita",URI="https://vixcloud.co/playlist/274438?type=subtitle&rendition=5-ita&token=rE-R01nYsIM8a4NkBowCtQ&expires=1752746791&edge=sc-u13-01"
         * #EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS="avc1.640028,mp4a.40.2",RESOLUTION=854x480,AUDIO="audio",SUBTITLES="subs"
         * https://vixcloud.co/playlist/274438?type=video&rendition=480p&token=9vYfo_rGTzt6ns19gvR0NQ&expires=1752746791&edge=sc-u13-01
         * #EXT-X-STREAM-INF:BANDWIDTH=2150000,CODECS="avc1.640028,mp4a.40.2",RESOLUTION=1280x720,AUDIO="audio",SUBTITLES="subs"
         * https://vixcloud.co/playlist/274438?type=video&rendition=720p&token=9d2Xva5pQQA4zpQdLk1_sw&expires=1752746791&edge=sc-u13-01
         * #EXT-X-STREAM-INF:BANDWIDTH=4500000,CODECS="avc1.640028,mp4a.40.2",RESOLUTION=1920x1080,AUDIO="audio",SUBTITLES="subs"
         * https://vixcloud.co/playlist/274438?type=video&rendition=1080p&token=xEfP4QUI9tG-E6whlvwsig&expires=1752746791&edge=sc-u13-01
         *
         */
        return variants.map { variant ->
            val attributes = variant.attributes
            val resolution = attributes["RESOLUTION"]
                ?.let { resolution ->
                    val standardQuality = QUALITY_REGEX.find(resolution)
                        ?.groupValues?.get(1)
                        ?.let { toStandardQuality(it) }

                    if (!standardQuality.isNullOrBlank()) {
                        "$standardQuality ($resolution)"
                    } else {
                        resolution
                    }
                }
            // BANDWIDTH is the peak rate; AVERAGE-BANDWIDTH is closer to actual data usage.
            val bandwidth = attributes["AVERAGE-BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: attributes["BANDWIDTH"]?.toLongOrNull()
            val bandwidthFormatted = bandwidth
                ?.formatBitrate()
                ?.takeIf(String::isNotEmpty)
            val streamName = listOfNotNull(resolution, bandwidthFormatted).joinToString(" - ")
                .takeIf { it.isNotBlank() }
                ?: "Video"

            val variantUrl = variant.url
            val filteredMasterUrl = if (streamInterceptor != null && variant.needsMasterPlaylist) {
                variant.buildMasterPlaylist(defaultAudio)?.let(streamInterceptor::register)
            } else {
                null
            }
            val videoUrl = filteredMasterUrl ?: variantUrl
            val videoSubtitleTracks = if (filteredMasterUrl != null) {
                subtitleList
            } else {
                subtitleList + variant.subtitleTracks
            }
            val videoAudioTracks = if (filteredMasterUrl != null) {
                audioList
            } else {
                val variantAudio = if (defaultAudio != null) {
                    variant.audioTracks.sortedByDescending(defaultAudio)
                } else {
                    variant.audioTracks
                }
                audioList + variantAudio
            }

            bandwidth to Video(
                url = videoUrl,
                quality = videoNameGen(streamName),
                videoUrl = videoUrl,
                headers = videoHeadersGen(headers, referer, variantUrl),
                subtitleTracks = videoSubtitleTracks,
                audioTracks = videoAudioTracks,
            )
        }
            .sortedByDescending { (bandwidth, _) ->
                bandwidth ?: 0L
            }
            .map { (_, video) -> video }
    }

    fun generateMasterHeaders(baseHeaders: Headers, referer: String): Headers = baseHeaders.newBuilder().apply {
        set("Accept", "*/*")
        if (referer.isNotEmpty()) {
            set("Origin", "https://${referer.toHttpUrl().host}")
            set("Referer", referer)
        }
    }.build()

    // ================================ DASH ================================

    /**
     * Extracts video information from a DASH .mpd file.
     *
     * @param mpdUrl the URL of the .mpd file
     * @param videoNameGen a function that generates a custom name for each video based on its quality
     *     - The parameter `quality` represents the quality of the video
     *     - Returns the custom name for the video
     * @param mpdHeaders the headers to be sent in the HTTP request for the MPD file
     * @param videoHeaders the headers to be sent in the HTTP requests for video segments
     * @param referer the referer header value to be sent in the HTTP requests (default: "")
     * @param subtitleList a list of subtitle tracks associated with the DASH file, will append to subtitles present in the dash file (default: empty list)
     * @param audioList a list of audio tracks associated with the DASH file, will append to audio tracks present in the dash file (default: empty list)
     * @return a list of Video objects
     */
    @Suppress("unused")
    fun extractFromDash(
        mpdUrl: String,
        videoNameGen: (String) -> String,
        mpdHeaders: Headers,
        videoHeaders: Headers,
        referer: String = mpdUrl.toDefaultReferer(),
        subtitleList: List<Track> = emptyList(),
        audioList: List<Track> = emptyList(),
        toStandardQuality: (String) -> String = { quality ->
            standardQuality(quality)
        },
    ): List<Video> = extractFromDash(
        mpdUrl,
        { videoRes, bandwidth ->
            listOfNotNull(videoNameGen(videoRes), bandwidth.toLongOrNull()?.formatBitrate()?.takeIf(String::isNotEmpty)).joinToString(" - ")
        },
        referer,
        { _, _ -> mpdHeaders },
        { _, _, _ -> videoHeaders },
        subtitleList,
        audioList,
        toStandardQuality,
    )

    /**
     * Extracts video information from a DASH .mpd file.
     *
     * @param mpdUrl the URL of the .mpd file
     * @param videoNameGen a function that generates a custom name for each video based on its quality
     *     - The parameter `quality` represents the quality of the video
     *     - Returns the custom name for the video, with ` - <BANDWIDTH>` added to the end
     * @param referer the referer header value to be sent in the HTTP requests (default: "")
     * @param mpdHeadersGen a function that generates headers for the .mpd request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - Returns the updated headers for the .mpd request (default: generateMasterHeaders(baseHeaders, referer))
     * @param videoHeadersGen a function that generates headers for each video request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - The third parameter `videoUrl` represents the URL of the video
     *     - Returns the updated headers for the video segment request (default: generateMasterHeaders(baseHeaders, referer))
     * @param subtitleList a list of subtitle tracks associated with the DASH file, will append to subtitles present in the dash file (default: empty list)
     * @param audioList a list of audio tracks associated with the DASH file, will append to audio tracks present in the dash file (default: empty list)
     * @return a list of Video objects
     */
    fun extractFromDash(
        mpdUrl: String,
        videoNameGen: (String) -> String,
        referer: String = mpdUrl.toDefaultReferer(),
        mpdHeadersGen: (Headers, String) -> Headers = ::generateMasterHeaders,
        videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, referer, _ ->
            generateMasterHeaders(baseHeaders, referer)
        },
        subtitleList: List<Track> = emptyList(),
        audioList: List<Track> = emptyList(),
        toStandardQuality: (String) -> String = { quality ->
            standardQuality(quality)
        },
    ): List<Video> = extractFromDash(
        mpdUrl,
        { videoRes, bandwidth ->
            listOfNotNull(videoNameGen(videoRes), bandwidth.toLongOrNull()?.formatBitrate()?.takeIf(String::isNotEmpty)).joinToString(" - ")
        },
        referer,
        mpdHeadersGen,
        videoHeadersGen,
        subtitleList,
        audioList,
        toStandardQuality,
    )

    /**
     * Extracts video information from a DASH .mpd file.
     *
     * @param mpdUrl the URL of the .mpd file
     * @param videoNameGen a function that generates a custom name for each video based on its quality and bandwidth
     *     - The parameter `quality` represents the quality of the video segment
     *     - The parameter `bandwidth` represents the bandwidth of the video segment, in bits per second
     *     - Returns the custom name for the video
     * @param referer the referer header value to be sent in the HTTP requests (default: "")
     * @param mpdHeadersGen a function that generates headers for the .mpd request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - Returns the updated headers for the .mpd request (default: generateMasterHeaders(baseHeaders, referer))
     * @param videoHeadersGen a function that generates headers for each video request
     *     - The first parameter `baseHeaders` represents the class constructor `headers`
     *     - The second parameter `referer` represents the referer header value
     *     - The third parameter `videoUrl` represents the URL of the video
     *     - Returns the updated headers for the video segment request (default: generateMasterHeaders(baseHeaders, referer))
     * @param subtitleList a list of subtitle tracks associated with the DASH file, will append to subtitles present in the dash file (default: empty list)
     * @param audioList a list of audio tracks associated with the DASH file, will append to audio tracks present in the dash file (default: empty list)
     * @return a list of Video objects
     */
    @Suppress("MemberVisibilityCanBePrivate", "DEPRECATION") // Retain the legacy Video ABI for extensions targeting lib 14.
    fun extractFromDash(
        mpdUrl: String,
        videoNameGen: (String, String) -> String,
        referer: String = mpdUrl.toDefaultReferer(),
        mpdHeadersGen: (Headers, String) -> Headers = ::generateMasterHeaders,
        videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, referer, _ ->
            generateMasterHeaders(baseHeaders, referer)
        },
        subtitleList: List<Track> = emptyList(),
        audioList: List<Track> = emptyList(),
        toStandardQuality: (String) -> String = { quality ->
            standardQuality(quality)
        },
    ): List<Video> {
        val mpdHeaders = mpdHeadersGen(headers, referer)

        val doc = client.newCall(GET(mpdUrl, mpdHeaders))
            .execute().useAsJsoup()

        // Get audio tracks
        val audioTracks = audioList + doc.select("Representation[mimetype~=audio]").map { audioSrc ->
            val bandwidth = audioSrc.attr("bandwidth").toLongOrNull()?.formatBitrate() ?: ""
            Track(audioSrc.text(), bandwidth)
        }

        return doc.select("Representation[mimetype~=video]").map { videoSrc ->
            val bandwidth = videoSrc.attr("bandwidth")
            val res = videoSrc.attr("height")
                .let(toStandardQuality)
                .let { "$it (${videoSrc.attr("width")}x${videoSrc.attr("height")})" }
            val videoUrl = videoSrc.text()

            Video(
                videoUrl = videoUrl,
                videoTitle = videoNameGen(res, bandwidth),
                audioTracks = audioTracks,
                subtitleTracks = subtitleList,
                headers = videoHeadersGen(headers, referer, videoUrl),
            )
        }
    }

    // ============================= Utilities ==============================

    private fun String.toDefaultReferer(): String = try {
        toHttpUrl().run { "$scheme://$host/" }
    } catch (_: IllegalArgumentException) {
        ""
    }

    /** Formats an HLS/DASH bandwidth, which is given in bits per second. */
    private fun Long.formatBitrate(): String = when {
        this >= 1_000_000L -> "%.2f Mbps".format(this / 1_000_000.0)
        this >= 1_000L -> "${this / 1_000} kbps"
        this > 0L -> "$this bps"
        else -> ""
    }

    /** Returns the closest standard resolution label, such as `720p`, for a pixel height. */
    fun standardQuality(quality: String): String {
        val intQuality = quality.trim().toIntOrNull() ?: return quality
        val result = STANDARD_QUALITIES.minByOrNull { abs(it - intQuality) } ?: intQuality
        return "${result}p"
    }

    /**
     * When the regex finds a match (illegal newlines), this function is called to replace them.
     * Instead of just deleting the lines (which might mess up the visual timing/positioning intended by the creator),
     * it replaces them with non-breaking spaces (`&nbsp;`).
     * This preserves the "height" or "spacing" of the original text without breaking the VTT file structure.
     */
    private fun cleanSubtitleData(matchResult: MatchResult): String {
        val lineCount = matchResult.groupValues[1].count { it == '\n' }
        return "\n" + "&nbsp;\n".repeat(lineCount - 1)
    }

    /**
     * Fix a common issue in VTT (WebVTT) subtitle files where extra or unexpected newline characters break the subtitle format,
     * potentially causing players to fail to render them correctly.
     */
    fun fixSubtitles(subtitleList: List<Track>): List<Track> = subtitleList.parallelMapNotNullBlocking { track ->
        runCatching {
            val subData = client.newCall(GET(track.url))
                .awaitSuccess().bodyString()

            val file = File.createTempFile("subs", ".vtt")
                .also(File::deleteOnExit)

            val vttData = toWebVtt(subData)
            // Only WebVTT (or data converted to it) gets the gap cleanup; formats like ASS/SSA
            // legitimately use blank lines between sections and must not be touched by it.
            val cleanedData = if (vttData.startsWith("WEBVTT")) {
                FIX_SUBTITLE_REGEX.replace(vttData, ::cleanSubtitleData)
            } else {
                vttData
            }
            file.writeText(cleanedData)
            val uri = Uri.fromFile(file)

            Track(uri.toString(), track.lang)
        }.onFailure { e ->
            Log.w("PlaylistUtils", "Failed to process subtitle track (${track.lang}): ${e.javaClass.simpleName}: ${e.message}")
        }.getOrNull()
    }

    /**
     * Converts SubRip subtitle data to WebVTT, leaving anything else unchanged.
     *
     * Some hosters serve SubRip content from a `.vtt` URL or behind a `text/vtt` content type.
     * Players that sniff the format from the content cope with that, but ones that trust the
     * declared type do not, so the data is normalized to match what it claims to be: WebVTT
     * requires the `WEBVTT` header, and its cue timings use a dot as the decimal separator
     * instead of SubRip's comma.
     *
     * SubRip's numeric cue indexes are dropped, because a WebVTT cue identifier is optional and
     * keeping them breaks [FIX_SUBTITLE_REGEX], which runs next: its lookahead only accepts a cue
     * timing directly after a blank line, so an index line in between makes it treat every single
     * cue boundary as an illegal gap and replace it with a `&nbsp;` line. That collapses the blank
     * lines WebVTT needs to separate cues and leaves a file a player loads but cannot render.
     *
     * Data that already is WebVTT, and data in a format that carries no SubRip cue timing at all
     * (SubStation Alpha, for instance), is returned as-is rather than being given a header it
     * cannot back up.
     */
    private fun toWebVtt(subData: String): String {
        val data = subData.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trimStart()
        if (data.startsWith("WEBVTT") || !SRT_TIMECODE_REGEX.containsMatchIn(data)) return data
        val cues = SRT_TIMECODE_REGEX.replace(data, "$1.$2 --> $3.$4")
        return "WEBVTT\n\n" + SRT_CUE_INDEX_REGEX.replace(cues, "")
    }

    companion object {
        /**
         * This regex identifies "illegal" gaps or line breaks within a subtitle file.
         *
         * * `$`: Matches the end of a line.
         * * `(\n{2,})`: Captures a group of two or more consecutive newline characters. In VTT files, a double newline usually indicates the end of one "cue" (subtitle block) and the start of another.
         * * The negative lookahead checks that what follows the newlines is NOT the start of legitimate WebVTT content. It accepts:
         *     - A VTT timestamp (e.g., `00:00:10.000 --> 00:00:12.000`).
         *     - A `NOTE` block start (`NOTE` followed by whitespace, newline, or end of line).
         *     - A `STYLE` or `REGION` block start (followed by whitespace, newline, or end of line).
         *     - Any single non-blank cue identifier line immediately followed by a cue timing line on the next line (a valid WebVTT cue with an identifier).
         *
         * **Logic**: If the code finds multiple empty lines, but the next thing it sees isn't a new timestamp, `NOTE`/`STYLE`/`REGION` block, or an identifier line leading into a timing line, it assumes those empty lines are garbage or mid-text breaks that will break the parser.
         */
        private val FIX_SUBTITLE_REGEX = Regex("""$(\n{2,})(?!(?:(?:\d+:)*\d+(?:\.\d+)?\s-+>\s(?:\d+:)*\d+(?:\.\d+)?|(?:NOTE|STYLE|REGION)(?:[ \t\n]|$)|[^\n]+\n(?:(?:\d+:)*\d+(?:\.\d+)?\s-+>\s)))""", RegexOption.MULTILINE)

        /**
         * Matches a SubRip cue timing line, e.g. `00:00:03,520 --> 00:00:05,240`.
         *
         * The hour part is optional, and either a comma or a dot is accepted as the decimal
         * separator so that partly converted data is matched too. Commas inside dialogue are never
         * touched, because a match has to contain the `-->` arrow, and anything trailing the end
         * timestamp (WebVTT cue settings) is left in place.
         */
        private val SRT_TIMECODE_REGEX by lazy {
            Regex("""((?:\d{1,3}:)?\d{1,3}:\d{2})[,.](\d{1,3})[ \t]*-->[ \t]*((?:\d{1,3}:)?\d{1,3}:\d{2})[,.](\d{1,3})""")
        }

        /**
         * Matches a SubRip numeric cue index on its own line, immediately followed by the cue
         * timing line. Applied after [SRT_TIMECODE_REGEX] has already converted the timings, so
         * only the dot form needs matching here.
         */
        private val SRT_CUE_INDEX_REGEX by lazy {
            Regex("""^\d+[ \t]*\n(?=(?:\d{1,3}:)?\d{1,3}:\d{2}\.\d{1,3}[ \t]*-->)""", RegexOption.MULTILINE)
        }

        private val QUALITY_REGEX by lazy { Regex("""[xX](\d+)""") }

        private val STANDARD_QUALITIES = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160)
    }
}
