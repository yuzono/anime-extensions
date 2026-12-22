package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import android.util.Base64
import eu.kanade.tachiyomi.animeextension.all.animex.ANIMEX_API_UA
import eu.kanade.tachiyomi.animeextension.all.animex.AnimexProxy
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object VidcloudHostResolver : HostResolver {
    override val id = "vidcloud"
    override val displayName = "Zoro (Vidcloud)"

    private const val VIDCLOUD_ORIGIN = "https://vidcloud.se"
    private val EPISODE_ID_REGEX = Regex(""""episodeId"\s*:\s*(\d+)""")
    private val STREAM_INF_REGEX = Regex("""#EXT-X-STREAM-INF:([^\r\n]+)\r?\n([^\r\n]+)""")
    private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""")
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

    @Volatile
    private var streamProxy: VidcloudStreamProxy? = null

    private fun getStreamProxy(client: OkHttpClient): VidcloudStreamProxy {
        streamProxy?.let { return it }
        return synchronized(this) {
            streamProxy ?: VidcloudStreamProxy(client).also { streamProxy = it }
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
        val anilistId = extractAnilistId(slug, watchPath) ?: return emptyList()
        val lang = if (type.equals("dub", ignoreCase = true)) "dub" else "sub"
        val embedUrl = "$VIDCLOUD_ORIGIN/s-1/$anilistId/$epNum/$lang"

        val vidcloudHeaders = baseHeaders.newBuilder()
            .set("Referer", "https://animex.one/")
            .build()

        val episodeId = try {
            client.newCall(GET(embedUrl, vidcloudHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val html = resp.body.string()
                EPISODE_ID_REGEX.find(html)?.groupValues?.get(1)?.toIntOrNull()
            }
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val entries = VidcloudNativeResolver.resolve(episodeId, client, json)
        if (entries.isEmpty()) return emptyList()

        val streamHeaders = baseHeaders.newBuilder()
            .set("Origin", VIDCLOUD_ORIGIN)
            .set("Referer", "$VIDCLOUD_ORIGIN/")
            .build()

        val localProxy = getStreamProxy(client)
        val videos = mutableListOf<Video>()
        val langBadge = lang.uppercase()

        for (entry in entries) {
            val srcList = (entry["source"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            val singleSrc = entry["source"] as? JsonObject
            val src = if (!srcList.isNullOrEmpty()) {
                srcList.find { it["label"]?.jsonPrimitive?.contentOrNull.equals(lang, ignoreCase = true) }
                    ?: srcList.first()
            } else {
                singleSrc ?: continue
            }

            val masterUrl = src["src"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: src["file"]?.jsonPrimitive?.contentOrNull
                ?: continue
            if (!masterUrl.startsWith("http")) continue

            val subtitles = (entry["tracks"] as? JsonArray)?.mapNotNull { item ->
                val track = item.jsonObject
                val label = track["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (label.equals("chapter", ignoreCase = true)) return@mapNotNull null
                val file = track["vtt_url"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: track["url"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                Track(file, label)
            } ?: emptyList()

            val rawPlaylist = try {
                client.newCall(GET(masterUrl, streamHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body.string()
                }
            } catch (_: Exception) {
                null
            } ?: continue

            val master = Em3u8.decrypt(rawPlaylist)
                ?: rawPlaylist.takeIf { it.trimStart().startsWith("#EXTM3U") }
                ?: continue

            val referer = "$VIDCLOUD_ORIGIN/"
            val audioLines = master.lines()
                .filter { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
                .map { line ->
                    URI_ATTR_REGEX.replace(line) { match ->
                        val resolved = resolveUrl(masterUrl, match.groupValues[1])
                        "URI=\"${localProxy.relay(resolved, referer)}\""
                    }
                }

            val streamInfos = STREAM_INF_REGEX.findAll(master).toList()
            if (streamInfos.isEmpty()) {
                val declared = src["quality"]?.jsonPrimitive?.contentOrNull ?: "Auto"
                val miniMaster = buildString {
                    append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                    audioLines.forEach { append(it).append('\n') }
                    append("#EXT-X-STREAM-INF:BANDWIDTH=0\n")
                    append(localProxy.relay(masterUrl, referer)).append('\n')
                }
                videos.add(
                    Video(
                        videoUrl = localProxy.serveText(miniMaster, "application/vnd.apple.mpegurl"),
                        videoTitle = "ZORO: $declared ($langBadge)",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            } else {
                for (match in streamInfos) {
                    val attrs = match.groupValues[1]
                    val uri = match.groupValues[2].trim()
                    val height = RESOLUTION_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull()
                    val qualityLabel = if (height != null) "${height}p" else "Auto"
                    val resolvedVariant = resolveUrl(masterUrl, uri)
                    val miniMaster = buildString {
                        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                        audioLines.forEach { append(it).append('\n') }
                        append("#EXT-X-STREAM-INF:").append(attrs).append('\n')
                        append(localProxy.relay(resolvedVariant, referer)).append('\n')
                    }
                    videos.add(
                        Video(
                            videoUrl = localProxy.serveText(miniMaster, "application/vnd.apple.mpegurl"),
                            videoTitle = "ZORO: $qualityLabel ($langBadge)",
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        ),
                    )
                }
            }
        }

        return videos
    }

    private fun extractAnilistId(slug: String, watchPath: String): Int? {
        if (watchPath.contains("-episode-")) {
            watchPath.substringBefore("-episode-").substringAfterLast("-").toIntOrNull()?.let { return it }
        }
        return slug.substringAfterLast("-").toIntOrNull()
    }

    private fun resolveUrl(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        return try {
            java.net.URI(base).resolve(target).toString()
        } catch (_: Exception) {
            target
        }
    }
}

private object VidcloudNativeResolver {
    private const val GATEWAY_URL = "https://s.vidcloud.se"
    private const val KDF_INFO = "vhost/runtime/v2:POST:/i/1448x"
    private const val ORIGIN = "https://vidcloud.se"

    private val random = SecureRandom()

    fun resolve(episodeId: Int, client: OkHttpClient, json: Json): List<JsonObject> = try {
        val bootHeaders = Headers.Builder()
            .set("User-Agent", ANIMEX_API_UA)
            .set("Origin", ORIGIN)
            .set("Referer", "$ORIGIN/")
            .build()

        val bootPng = client.newCall(GET("$GATEWAY_URL/i/1448b", bootHeaders)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.bytes()
        }

        val bootJson = String(extractPngChunk(bootPng, "pbCf") ?: return emptyList(), Charsets.UTF_8)
        val boot = json.parseToJsonElement(bootJson).jsonObject
        if (boot["v"]?.jsonPrimitive?.intOrNull != 2) return emptyList()

        val epoch = boot["epoch"]?.jsonPrimitive?.longOrNull ?: return emptyList()
        val serverTime = boot["time"]?.jsonPrimitive?.longOrNull ?: return emptyList()
        val srvPubBytes = base64UrlDecode(boot["publicKey"]?.jsonPrimitive?.contentOrNull ?: return emptyList())
        val challenge = base64UrlDecode(boot["challenge"]?.jsonPrimitive?.contentOrNull ?: return emptyList())
        if (srvPubBytes.size != 65 || srvPubBytes[0] != 0x04.toByte() || challenge.size != 16) return emptyList()

        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val keyPair = kpg.generateKeyPair()
        val myPub = keyPair.public as ECPublicKey
        val pubBytes = encodeUncompressedPoint(myPub)

        val peerPoint = ECPoint(
            BigInteger(1, srvPubBytes.copyOfRange(1, 33)),
            BigInteger(1, srvPubBytes.copyOfRange(33, 65)),
        )
        val peerPub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(peerPoint, myPub.params))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(peerPub, true)
            generateSecret()
        }

        val prk = hmacSha256(challenge, shared)
        val aesKey = hmacSha256(prk, KDF_INFO.toByteArray(Charsets.UTF_8) + byteArrayOf(1))

        val originBytes = ORIGIN.toByteArray(Charsets.UTF_8)
        val aad = ByteBuffer.allocate(4 + 4 + 8 + 2 + pubBytes.size + 2).apply {
            put("VHR2".toByteArray(Charsets.US_ASCII))
            put(2.toByte())
            put(0.toByte())
            put(0.toByte())
            put(0.toByte())
            putLong(epoch)
            putShort(pubBytes.size.toShort())
            put(pubBytes)
            putShort(0.toShort())
        }.array()

        val iv = ByteArray(12).also { random.nextBytes(it) }
        val nonce = randomBytes16()
        val nowWithOffset = System.currentTimeMillis() / 1000L + (serverTime - System.currentTimeMillis() / 1000L)
        val plaintext = ByteBuffer.allocate(1 + 8 + 8 + 16 + 2 + originBytes.size + challenge.size).apply {
            put(1.toByte())
            putLong(episodeId.toLong())
            putLong(nowWithOffset)
            put(nonce)
            putShort(originBytes.size.toShort())
            put(originBytes)
            put(challenge)
        }.array()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
        }
        val ciphertext = cipher.doFinal(plaintext)

        val requestBody = ByteArray(aad.size + iv.size + ciphertext.size).apply {
            System.arraycopy(aad, 0, this, 0, aad.size)
            System.arraycopy(iv, 0, this, aad.size, iv.size)
            System.arraycopy(ciphertext, 0, this, aad.size + iv.size, ciphertext.size)
        }.toRequestBody("application/octet-stream".toMediaType())

        val postReq = Request.Builder()
            .url("$GATEWAY_URL/i/1448x")
            .post(requestBody)
            .headers(bootHeaders)
            .build()

        val respPng = client.newCall(postReq).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.bytes()
        }

        val vpag = extractPngChunk(respPng, "vpAg") ?: return emptyList()
        if (vpag.size < 33 || String(vpag, 0, 4, Charsets.US_ASCII) != "VHS2" || vpag[4] != 2.toByte()) {
            return emptyList()
        }

        val respAad = vpag.copyOfRange(0, 5)
        val respIv = vpag.copyOfRange(5, 17)
        val respCt = vpag.copyOfRange(17, vpag.size)

        val decCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, respIv))
            updateAAD(respAad)
        }
        val dec = decCipher.doFinal(respCt)
        if (dec.size < 5) return emptyList()

        var seed = ByteBuffer.wrap(dec, 0, 4).int.let { if (it == 0) 0x9e3779b9.toInt() else it }
        for (i in 4 until dec.size) {
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            dec[i] = (dec[i].toInt() xor (seed ushr 24)).toByte()
        }

        val payloadJson = String(dec, 4, dec.size - 4, Charsets.UTF_8)
        val payload = json.parseToJsonElement(payloadJson).jsonObject
        val pArray = payload["p"] as? JsonArray ?: return emptyList()
        pArray.mapNotNull { it as? JsonObject }
    } catch (_: Exception) {
        emptyList()
    }

    private fun randomBytes16(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun base64UrlDecode(s: String): ByteArray = Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun encodeUncompressedPoint(pub: ECPublicKey): ByteArray {
        val x = bigIntTo32Bytes(pub.w.affineX)
        val y = bigIntTo32Bytes(pub.w.affineY)
        return byteArrayOf(0x04) + x + y
    }

    private fun bigIntTo32Bytes(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun extractPngChunk(data: ByteArray, tag: String): ByteArray? {
        if (data.size < 20) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in sig.indices) {
            if (data[i] != sig[i]) return null
        }
        var pos = 8
        while (pos + 12 <= data.size) {
            val len = ByteBuffer.wrap(data, pos, 4).int
            if (len < 0 || pos + 12 + len > data.size) return null
            val type = String(data, pos + 4, 4, Charsets.US_ASCII)
            if (type == tag) return data.copyOfRange(pos + 8, pos + 8 + len)
            pos += 12 + len
        }
        return null
    }
}

private object Em3u8 {
    private const val PREFIX = "EM3U8v1:"
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH = 16

    private val KEY = byteArrayOf(
        0x6e.toByte(), 0xe2.toByte(), 0x72.toByte(), 0x13.toByte(),
        0x27.toByte(), 0xed.toByte(), 0x46.toByte(), 0x9b.toByte(),
        0xb6.toByte(), 0xd9.toByte(), 0x3a.toByte(), 0xb9.toByte(),
        0xb7.toByte(), 0xa8.toByte(), 0x38.toByte(), 0x04.toByte(),
        0x51.toByte(), 0x90.toByte(), 0xb5.toByte(), 0xba.toByte(),
        0x85.toByte(), 0xd9.toByte(), 0xce.toByte(), 0xa3.toByte(),
        0xb1.toByte(), 0xe1.toByte(), 0x78.toByte(), 0x05.toByte(),
        0xf7.toByte(), 0xb4.toByte(), 0xae.toByte(), 0xf6.toByte(),
    )

    fun decrypt(payload: String): String? {
        val trimmed = payload.trimStart().removePrefix("\uFEFF")
        if (!trimmed.startsWith(PREFIX)) return null
        return try {
            val raw = Base64.decode(trimmed.removePrefix(PREFIX).trim(), Base64.DEFAULT)
            if (raw.size < IV_LENGTH + TAG_LENGTH + 1) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(KEY, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, IV_LENGTH)),
            )
            String(cipher.doFinal(raw, IV_LENGTH, raw.size - IV_LENGTH), Charsets.UTF_8)
                .takeIf { it.trimStart().startsWith("#EXTM3U") }
        } catch (_: Exception) {
            null
        }
    }
}

private class VidcloudStreamProxy(private val client: OkHttpClient) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var port: Int = 0

    private val textStore = ConcurrentHashMap<String, Pair<ByteArray, String>>()

    fun serveText(content: String, mime: String): String {
        start()
        if (textStore.size >= 128) textStore.clear()
        val id = UUID.randomUUID().toString().replace("-", "")
        textStore[id] = content.toByteArray(Charsets.UTF_8) to mime
        return "http://127.0.0.1:$port/text?id=$id"
    }

    fun relay(url: String, referer: String): String {
        start()
        return "http://127.0.0.1:$port/relay?url=${URLEncoder.encode(url, "UTF-8")}&ref=${URLEncoder.encode(referer, "UTF-8")}"
    }

    @Synchronized
    private fun start() {
        if (serverSocket != null && !serverSocket!!.isClosed) return
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        port = ss.localPort
        serverSocket = ss
        Thread({
            while (!ss.isClosed) {
                try {
                    val socket = ss.accept()
                    executor.execute { handle(socket) }
                } catch (_: Exception) {
                    if (ss.isClosed) break
                }
            }
        }, "vidcloud-proxy").apply { isDaemon = true }.start()
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            val input = s.getInputStream().bufferedReader()
            val reqLine = input.readLine() ?: return
            while (true) {
                val h = input.readLine()
                if (h.isNullOrEmpty()) break
            }
            val parts = reqLine.split(" ")
            val pathAndQuery = parts.getOrNull(1) ?: return
            val query = pathAndQuery.substringAfter("?", "")
            val params = query.split("&").mapNotNull {
                val idx = it.indexOf('=')
                if (idx <= 0) {
                    null
                } else {
                    URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }
            }.toMap()

            val out = s.getOutputStream()
            when {
                pathAndQuery.startsWith("/text") -> {
                    val entry = textStore[params["id"]]
                    if (entry == null) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    } else {
                        val (bytes, mime) = entry
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(bytes)
                    }
                }

                pathAndQuery.startsWith("/relay") -> {
                    val targetUrl = params["url"] ?: run {
                        out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        return
                    }
                    val referer = params["ref"] ?: "https://vidcloud.se/"
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", ANIMEX_API_UA)
                        .header("Referer", referer)
                        .header("Origin", referer.trimEnd('/'))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            out.write("HTTP/1.1 ${resp.code} Error\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            return
                        }
                        val bytes = resp.body.bytes()
                        val asText = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
                        val decrypted = asText?.let { Em3u8.decrypt(it) }
                            ?: asText?.takeIf { it.trimStart().startsWith("#EXTM3U") }
                        if (decrypted != null) {
                            val rewritten = decrypted.lines().joinToString("\n") { line ->
                                val trimmed = line.trim()
                                when {
                                    trimmed.isEmpty() -> ""

                                    trimmed.startsWith("#") -> {
                                        if (trimmed.contains("URI=\"")) {
                                            Regex("""URI="([^"]+)"""").replace(trimmed) { m ->
                                                val resolved = resolveUrl(targetUrl, m.groupValues[1])
                                                "URI=\"${relay(resolved, referer)}\""
                                            }
                                        } else {
                                            trimmed
                                        }
                                    }

                                    else -> relay(resolveUrl(targetUrl, trimmed), referer)
                                }
                            }.toByteArray(Charsets.UTF_8)
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${rewritten.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(rewritten)
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(bytes)
                        }
                    }
                }

                else -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
            out.flush()
        }
    }

    private fun resolveUrl(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        return try {
            java.net.URI(base).resolve(target).toString()
        } catch (_: Exception) {
            target
        }
    }
}
