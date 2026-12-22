package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import eu.kanade.tachiyomi.animeextension.all.animex.AnimexProxy
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

object ZenResolver : HostResolver {
    override val id = "zen"
    override val displayName = "Zen"

    private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
    private val HLS_SCRIPT_REGEX = Regex("""<script[^>]+src="([^"]*hls[^"]*\.js[^"]*)"""", RegexOption.IGNORE_CASE)
    private val XOR_MASK_REGEX = Regex("""new\s+Uint8Array\(\[([\d,\s]+)\]\)""")
    private val PLAYER_URL_REGEX = Regex("""https://flixcloud\.cc/e/[^"\\]+""")

    @Volatile
    private var proxyServer: FlixProxyServer? = null

    @Serializable
    private data class FlixcloudEmbedDataDto(
        val subtitles: List<FlixcloudSubtitleDto>? = null,
    )

    @Serializable
    private data class FlixcloudSubtitleDto(
        val url: String? = null,
        val language: String? = null,
    )

    @Serializable
    private data class DecFlixCloudTokenResponseDto(
        val status: Int = 0,
        val result: DecFlixCloudTokenResultDto? = null,
    )

    @Serializable
    private data class DecFlixCloudTokenResultDto(
        val token: String = "",
        val context: JsonObject,
    )

    @Serializable
    private data class DecFlixCloudStreamResponseDto(
        val status: Int = 0,
        val result: DecFlixCloudStreamResultDto? = null,
    )

    @Serializable
    private data class DecFlixCloudStreamResultDto(
        val stream: String = "",
        val context: JsonObject,
    )

    private fun getOrCreateProxyServer(headers: Headers, mask: ByteArray): FlixProxyServer {
        val current = proxyServer
        if (current != null && current.isAlive) {
            current.updateSegmentMask(mask)
            return current
        }
        return synchronized(this) {
            val recheck = proxyServer
            if (recheck != null && recheck.isAlive) {
                recheck.updateSegmentMask(mask)
                recheck
            } else {
                FlixProxyServer(headers, mask).apply {
                    start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                    proxyServer = this
                }
            }
        }
    }

    override suspend fun getVideos(
        slug: String,
        epNum: String,
        type: String,
        subStyle: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        proxy: AnimexProxy,
        json: Json,
        watchPath: String,
    ): List<Video> {
        val path = watchPath.ifBlank { "/watch/$slug-episode-$epNum" }.trimEnd('/')
        val dataUrl = "https://animex.one$path/__data.json?id=$slug"

        val watchHeaders = baseHeaders.newBuilder()
            .set("Referer", "https://animex.one/")
            .set("Accept", "*/*")
            .build()

        val playerUrl = try {
            client.newCall(GET(dataUrl, watchHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                PLAYER_URL_REGEX.find(resp.body.string())?.value
            }
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        return extractFlixCloud(playerUrl, type, client, baseHeaders, json)
    }

    private fun extractFlixCloud(
        playerUrl: String,
        type: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        json: Json,
    ): List<Video> {
        val flixHeaders = baseHeaders.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()

        val decHeaders = baseHeaders.newBuilder()
            .set("Accept", "*/*")
            .build()

        return try {
            val html = client.newCall(GET(playerUrl, flixHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            val fallbackMask = listOf(
                157, 42, 241, 71, 179, 142, 92, 112,
                166, 25, 228, 59, 216, 98, 15, 197,
            ).map { it.toByte() }.toByteArray()

            var xorMask: ByteArray? = null
            val scriptPath = HLS_SCRIPT_REGEX.find(html)?.groupValues?.get(1)
            if (scriptPath != null) {
                val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "${FlixProxyServer.FLIX_CLOUD_URL}$scriptPath"
                runCatching {
                    val jsContent = client.newCall(GET(scriptUrl, flixHeaders)).execute().use { it.body.string() }
                    xorMask = XOR_MASK_REGEX.find(jsContent)?.groupValues?.get(1)
                        ?.split(",")
                        ?.map { it.trim().toInt().toByte() }
                        ?.toByteArray()
                }
            }

            val rawJs = EMBED_DATA_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
            val rawJson = jsObjectToJson(rawJs)
            val embedDataDto = runCatching {
                json.decodeFromString<FlixcloudEmbedDataDto>(rawJson)
            }.getOrDefault(FlixcloudEmbedDataDto())

            val server = getOrCreateProxyServer(baseHeaders, xorMask ?: fallbackMask)

            val subtitleTracks = embedDataDto.subtitles
                ?.mapNotNull { sub ->
                    val subUrl = sub.url ?: return@mapNotNull null
                    Track(server.createSubtitleUrl(subUrl), sub.language ?: "Unknown")
                } ?: emptyList()

            val embedData = runCatching {
                val obj = json.parseToJsonElement(rawJson).jsonObject.toMutableMap()
                obj.remove("subtitles")
                obj.remove("intro_chapter")
                obj.remove("outro_chapter")
                JsonObject(obj).toString()
            }.getOrDefault(rawJson)

            val tokenPayload = """{"data":$embedData}"""
            val tokenDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=token")
                    .post(tokenPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                json.decodeFromString<DecFlixCloudTokenResponseDto>(resp.body.string())
            }

            if (tokenDto.status != 200 || tokenDto.result == null) return emptyList()

            val m3u8Body = client.newCall(
                GET("${FlixProxyServer.FLIX_CLOUD_URL}/api/m3u8/${tokenDto.result.token}", flixHeaders),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            val m3u8JsonElement = json.parseToJsonElement(m3u8Body)
            val streamPayload = buildJsonObject {
                putJsonObject("data") {
                    put("context", tokenDto.result.context)
                    put("stream_response", m3u8JsonElement.jsonObject)
                }
            }.toString()

            val streamDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=stream")
                    .post(streamPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                json.decodeFromString<DecFlixCloudStreamResponseDto>(resp.body.string())
            }

            if (streamDto.status != 200 || streamDto.result == null) return emptyList()

            val streamUrl = streamDto.result.stream
            val wPayload = streamDto.result.context["w_payload"]?.jsonPrimitive?.content ?: return emptyList()
            val localManifestUrl = server.createProxyUrl(streamUrl, wPayload)

            val playlistUtils = PlaylistUtils(client, baseHeaders)
            val categoryLabel = type.uppercase()
            playlistUtils.extractFromHls(
                playlistUrl = localManifestUrl,
                subtitleList = subtitleTracks,
                videoNameGen = { q -> "ZEN: $q ($categoryLabel)" },
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Converts a SvelteKit JavaScript object literal (unquoted keys, single-quoted strings,
     * `void 0` / `undefined` values) into valid JSON while leaving double-quoted strings intact.
     */
    private fun jsObjectToJson(input: String): String {
        val out = StringBuilder(input.length + 64)
        var i = 0
        val n = input.length
        var expectKeyOrClose = false

        while (i < n) {
            val c = input[i]
            when {
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val sc = input[i]
                        out.append(sc)
                        i++
                        if (sc == '\\' && i < n) {
                            out.append(input[i])
                            i++
                        } else if (sc == '"') {
                            break
                        }
                    }
                    expectKeyOrClose = false
                }

                c == '\'' -> {
                    out.append('"')
                    i++
                    while (i < n) {
                        val sc = input[i]
                        if (sc == '\\' && i + 1 < n) {
                            val next = input[i + 1]
                            if (next == '\'') {
                                out.append('\'')
                            } else {
                                out.append(sc).append(next)
                            }
                            i += 2
                        } else if (sc == '\'') {
                            i++
                            break
                        } else if (sc == '"') {
                            out.append("\\\"")
                            i++
                        } else {
                            out.append(sc)
                            i++
                        }
                    }
                    out.append('"')
                    expectKeyOrClose = false
                }

                c == '{' || c == ',' -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = true
                }

                c.isWhitespace() -> {
                    out.append(c)
                    i++
                }

                input.startsWith("void 0", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 6 >= n || !input[i + 6].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 6
                    expectKeyOrClose = false
                }

                expectKeyOrClose && (c.isLetter() || c == '_' || c == '$') -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_' || input[i] == '$')) {
                        i++
                    }
                    val ident = input.substring(start, i)
                    var j = i
                    while (j < n && input[j].isWhitespace()) j++
                    if (j < n && input[j] == ':') {
                        out.append('"').append(ident).append('"')
                    } else if (ident == "undefined") {
                        out.append("null")
                    } else {
                        out.append(ident)
                    }
                    expectKeyOrClose = false
                }

                !expectKeyOrClose && input.startsWith("undefined", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 9 >= n || !input[i + 9].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 9
                }

                else -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = false
                }
            }
        }
        return out.toString()
    }
}
