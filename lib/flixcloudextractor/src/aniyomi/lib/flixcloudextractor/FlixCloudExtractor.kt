package aniyomi.lib.flixcloudextractor

import android.content.SharedPreferences
import aniyomi.lib.flixcloudextractor.FlixCloudStreamInterceptor.Companion.DEC_API
import aniyomi.lib.flixcloudextractor.FlixCloudStreamInterceptor.Companion.MASK_SIZE
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Extracts the HLS streams of a FlixCloud embed (`https://flixcloud.cc/e/<id>`), with its subtitles,
 * intro/outro timestamps and seek previews. The stream's address is decrypted by enc-dec.app.
 *
 * The streams only play through a [FlixCloudStreamInterceptor], so the source has to be an `AniSource`:
 *
 * ```kotlin
 * private val flixCloudStream = FlixCloudStreamInterceptor { headers }
 * override val streamInterceptors = listOf(flixCloudStream)
 * private val flixCloudExtractor by lazy { FlixCloudExtractor(client, headers, flixCloudStream, preferences) }
 * ```
 *
 * @param client the source's own client: master playlists are read through [streamInterceptor].
 * @param headers the source's headers, sent with every request.
 * @param streamInterceptor the instance listed in the source's `streamInterceptors`.
 * @param preferences the source's preferences, where the last segment mask read from the player is
 * kept for when it can't be read again.
 */
class FlixCloudExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val streamInterceptor: FlixCloudStreamInterceptor,
    private val preferences: SharedPreferences,
) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val flixCloudHeaders by lazy {
        headers.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FLIXCLOUD_URL)
            .set("Referer", "$FLIXCLOUD_URL/")
            .build()
    }

    private val decHeaders by lazy {
        headers.newBuilder()
            .set("Accept", "*/*")
            .removeAll("Origin")
            .removeAll("Referer")
            .build()
    }

    /**
     * Returns a video per quality of the embed at [url], or an empty list if it can't be resolved.
     *
     * @param followEmbedTracks for a server that means one audio language, which the embed url's `a`
     * parameter picks (0, the default, is the original and 1 the dub): keeps only that audio track,
     * as the app would otherwise choose one by its own language settings, and lists the subtitles the
     * player turns on with it first. When false, every track is returned as listed.
     * @param videoNameGen builds each video's title from its quality.
     */
    suspend fun videosFromUrl(
        url: String,
        followEmbedTracks: Boolean = false,
        videoNameGen: (String) -> String = { quality -> quality },
    ): List<Video> = try {
        extractVideos(url, followEmbedTracks, videoNameGen)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    /** Seek previews of a video from [videosFromUrl], or null if it has none or is another server's. */
    suspend fun videoThumbnails(video: Video): VideoThumbnails? = video.internalData
        .takeIf { it.startsWith(THUMBNAILS_PREFIX) }
        ?.let { thumbnailsFromVtt(it.removePrefix(THUMBNAILS_PREFIX)) }

    /** Seek previews from the address of a FlixCloud thumbnail track. */
    suspend fun thumbnailsFromVtt(vttUrl: String): VideoThumbnails? {
        val url = vttUrl.toHttpUrlOrNull() ?: return null
        // The player resolves sprite paths against the vtt url as a directory
        val imageBase = url.newBuilder().addPathSegment("").build()
        return VideoThumbnails.fromVtt(client.get(url, flixCloudHeaders).body.string(), imageBase)
    }

    private suspend fun extractVideos(
        url: String,
        followEmbedTracks: Boolean,
        videoNameGen: (String) -> String,
    ): List<Video> {
        val html = client.get(url, flixCloudHeaders).body.string()
        val mask = fetchMask(html)?.also(::saveMask) ?: loadSavedMask()

        val json = EMBED_DATA_REGEX.find(html)?.groupValues?.get(1)?.let(::json5ToJson) ?: return emptyList()
        val data = json.parseAs<JsonObject>()
        val embed = runCatching { data.parseAs<EmbedData>() }.getOrDefault(EmbedData())
        val subtitles = embed.subtitleTracks(defaultsFirst = followEmbedTracks)
        installFonts(html, json, subtitles)

        val stream = resolveStream(JsonObject(data - UNUSED_KEYS)) ?: return emptyList()
        val wPayload = stream.context["w_payload"]?.stringOrNull ?: return emptyList()
        val playlistUrl = streamInterceptor.streamUrl(stream.stream, wPayload, mask)

        // The playlist is fetched with blocking calls
        val videos = withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                referer = FLIXCLOUD_URL,
                masterHeaders = flixCloudHeaders,
                videoHeaders = flixCloudHeaders,
                videoNameGen = videoNameGen,
                subtitleList = subtitles,
            )
        }
        // What extractFromHls returns when the master playlist fails to load, which can't be played
        if (playlistUrl.startsWith(DEC_API) && videos.singleOrNull()?.videoUrl == playlistUrl) return emptyList()

        val timestamps = embed.timestamps()
        return videos.map { video ->
            val embedAudio = video.audioTracks.getOrNull(embed.defaultAudioTrack ?: 0)
            video.copy(
                audioTracks = if (followEmbedTracks && embedAudio != null) listOf(embedAudio) else video.audioTracks,
                timestamps = timestamps.ifEmpty { video.timestamps },
                internalData = embed.thumbnailsVtt?.let { THUMBNAILS_PREFIX + it } ?: video.internalData,
            )
        }
    }

    private suspend fun resolveStream(embedData: JsonObject): StreamResult? {
        val token = client.post("$DEC_API/dec-flixcloud?type=token", decHeaders, TokenRequest(embedData).toJsonRequestBody())
            .parseAs<DecResponse<TokenResult>>().resultOrNull() ?: return null
        val encrypted = client.get("$FLIXCLOUD_URL/api/m3u8/${token.token}", flixCloudHeaders).parseAs<JsonObject>()
        val request = StreamRequest(StreamRequest.Data(token.context, encrypted))
        return client.post("$DEC_API/dec-flixcloud?type=stream", decHeaders, request.toJsonRequestBody())
            .parseAs<DecResponse<StreamResult>>().resultOrNull()
    }

    /**
     * HLS serves the same .ass subtitles as the MKV without its fonts, which breaks positioned
     * karaoke. They are put in mpv's fonts dir in the background, before playback starts.
     */
    private fun installFonts(html: String, embedJson: String, subtitles: List<Track>) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                FontCache.ensureFonts(client, flixCloudHeaders, html, embedJson, subtitles.map { it.url })
            } catch (_: Exception) {
            }
        }
    }

    // ============================ Segment mask ============================

    /** The mask is in the player's hls.js. */
    private suspend fun fetchMask(html: String): ByteArray? {
        val path = HLS_SCRIPT_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val scriptUrl = if (path.startsWith("http")) path else "$FLIXCLOUD_URL$path"
        return try {
            val script = client.get(scriptUrl, flixCloudHeaders).body.string()
            XOR_MASK_REGEX.find(script)?.groupValues?.get(1)?.let(::parseMask)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun loadSavedMask(): ByteArray? = preferences.getString(PREF_MASK_KEY, null)?.let(::parseMask)

    private fun saveMask(mask: ByteArray) {
        preferences.edit().putString(PREF_MASK_KEY, mask.joinToString(",") { (it.toInt() and 0xFF).toString() }).apply()
    }

    private fun parseMask(numbers: String): ByteArray? = numbers.split(",")
        .mapNotNull { it.trim().toIntOrNull()?.toByte() }
        .toByteArray()
        .takeIf { it.size == MASK_SIZE }

    /** Quotes the keys of the page's JavaScript object, and drops its trailing commas and undefined values. */
    private fun json5ToJson(json5: String): String = json5
        .replace(JSON5_KEY_REGEX) { "${it.groupValues[1]}\"${it.groupValues[2]}\"${it.groupValues[3]}" }
        .replace(JSON5_TRAILING_COMMA_REGEX, "$1")
        .replace(JSON5_UNDEFINED_REGEX, ": null")

    companion object {
        const val FLIXCLOUD_URL = "https://flixcloud.cc"

        /** Marks a video's `internalData` as the address of a thumbnail track, for [videoThumbnails]. */
        const val THUMBNAILS_PREFIX = "thumbnails_vtt::"

        private const val PREF_MASK_KEY = "flixcloud_xor_mask"

        // enc-dec.app doesn't need these
        private val UNUSED_KEYS = setOf("subtitles", "intro_chapter", "outro_chapter")

        private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\})\s*,\s*uses:""", RegexOption.DOT_MATCHES_ALL)
        private val HLS_SCRIPT_REGEX = Regex("""href="([^"]*hls\.js[^"]*)""")
        private val XOR_MASK_REGEX = Regex("""for\(var f=\[(\d{1,3}(?:,\d{1,3}){15})]""")

        private val JSON5_KEY_REGEX = Regex("""([{,]\s*)([\w_]+)(\s*:)""")
        private val JSON5_TRAILING_COMMA_REGEX = Regex(""",\s*([}\]])""")
        private val JSON5_UNDEFINED_REGEX = Regex(""":\s*undefined\b""")
    }
}
