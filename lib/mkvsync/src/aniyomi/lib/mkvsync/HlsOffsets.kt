package aniyomi.lib.mkvsync

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.Buffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Reads when the audio tracks of an HLS stream start, from the first MPEG-TS segment of each playlist. */
object HlsOffsets {
    private const val VIDEO_BYTES = 131_072L
    private const val AUDIO_BYTES = 65_536L
    private const val PACKET_SIZE = 188
    private const val SYNC_BYTE: Byte = 0x47

    private val bandwidthRegex = Regex("""[:,]BANDWIDTH=(\d+)""")
    private val uriRegex = Regex("""URI="([^"]+)"""")
    private val languageRegex = Regex("""LANGUAGE="([^"]+)"""")
    private val nameRegex = Regex("""NAME="([^"]+)"""")
    private val ivRegex = Regex("""IV=0[xX]([0-9a-fA-F]+)""")

    /**
     * How many ms after the video each audio language starts in [masterUrl], by ISO 639-2 code.
     * Empty if any of them can't be read: it has no separate audio playlists, or its segments aren't MPEG-TS.
     */
    suspend fun probe(client: OkHttpClient, masterUrl: String, headers: Headers): Map<String, Double> {
        val (base, lines) = client.playlist(masterUrl.toHttpUrl(), headers) ?: return emptyMap()
        val video = lines.withIndex()
            .filter { it.value.startsWith("#EXT-X-STREAM-INF:") }
            .minByOrNull { bandwidthRegex.find(it.value)?.groupValues?.get(1)?.toLong() ?: Long.MAX_VALUE }
            ?.let { (index, _) -> lines.drop(index + 1).firstOrNull { !it.startsWith("#") } }
            ?.let(base::resolve) ?: return emptyMap()
        val audio = buildMap {
            lines.filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }.forEach { line ->
                val uri = uriRegex.find(line)?.groupValues?.get(1) ?: return@forEach
                val language = audioLanguage(languageRegex.find(line)?.groupValues?.get(1), nameRegex.find(line)?.groupValues?.get(1), uri)
                val url = base.resolve(uri)
                if (language != null && url != null && language !in this) put(language, url)
            }
        }
        if (audio.isEmpty()) return emptyMap()

        return coroutineScope {
            val videoStart = async { startMs(client, video, headers, VIDEO_BYTES, isVideo = true) }
            val audioStarts = audio.mapValues { async { startMs(client, it.value, headers, AUDIO_BYTES, isVideo = false) } }
            val start = videoStart.await()
            val offsets = audioStarts.mapValues { (_, audioStart) -> start?.let { audioStart.await()?.minus(it) } }
            if (null in offsets.values) emptyMap() else offsets.mapValues { it.value!! }
        }
    }

    private suspend fun OkHttpClient.playlist(url: HttpUrl, headers: Headers): Pair<HttpUrl, List<String>>? = read(url, headers) { response ->
        if (!response.isSuccessful) return@read null
        response.request.url to response.body.string().lines().map(String::trim).filter(String::isNotEmpty)
    }

    private suspend fun startMs(client: OkHttpClient, playlistUrl: HttpUrl, headers: Headers, maxBytes: Long, isVideo: Boolean): Double? {
        val (base, lines) = client.playlist(playlistUrl, headers) ?: return null
        val segmentIndex = lines.indexOfFirst { !it.startsWith("#") }
        if (segmentIndex < 0) return null
        val tags = lines.take(segmentIndex)
        // Part of a larger file: reading its start could give the time of another segment
        if (tags.any { it.startsWith("#EXT-X-BYTERANGE:") }) return null
        val segment = base.resolve(lines[segmentIndex]) ?: return null

        val keyTag = tags.lastOrNull { it.startsWith("#EXT-X-KEY:") && "METHOD=NONE" !in it }
        val cipher = keyTag?.let { tag ->
            if ("METHOD=AES-128" !in tag) return null
            val keyUrl = uriRegex.find(tag)?.groupValues?.get(1)?.let(base::resolve) ?: return null
            val key = client.read(keyUrl, headers) { if (it.isSuccessful) it.body.bytes() else null }
            if (key?.size != 16) return null
            val sequence = tags.firstNotNullOfOrNull { it.substringAfter("#EXT-X-MEDIA-SEQUENCE:", "").toLongOrNull() } ?: 0L
            val iv = ivRegex.find(tag)?.groupValues?.get(1) ?: sequence.toString(16)
            Cipher.getInstance("AES/CBC/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv.padStart(32, '0').hexToByteArray()))
            }
        }

        val data = client.read(segment, headers) { response ->
            if (!response.isSuccessful) return@read null
            val source = response.body.source()
            source.request(maxBytes)
            Buffer().apply { write(source.buffer, minOf(maxBytes, source.buffer.size)) }.readByteArray()
        } ?: return null
        return firstPtsMs(cipher?.doFinal(data, 0, data.size and 15.inv()) ?: data, isVideo)
    }

    /** Earliest frame time in the MPEG-TS [data]. */
    private fun firstPtsMs(data: ByteArray, isVideo: Boolean): Double? {
        val sync = (0..minOf(data.size - PACKET_SIZE * 2 - 1, 1024))
            .firstOrNull { i -> (0..2).all { data[i + it * PACKET_SIZE] == SYNC_BYTE } } ?: return null
        var minPts = Long.MAX_VALUE
        for (i in sync..data.size - PACKET_SIZE step PACKET_SIZE) {
            if (data[i] != SYNC_BYTE) break
            fun byte(offset: Int) = data[offset].toLong() and 0xFF
            val startsFrame = byte(i + 1) and 0x40 != 0L
            val hasPayload = byte(i + 3) and 0x10 != 0L
            val hasAdaptation = byte(i + 3) and 0x20 != 0L
            val pos = i + 4 + if (hasAdaptation) 1 + byte(i + 4).toInt() else 0
            if (!startsFrame || !hasPayload || pos + 14 > i + PACKET_SIZE) continue
            if (byte(pos) != 0L || byte(pos + 1) != 0L || byte(pos + 2) != 1L) continue
            if (byte(pos + 3) !in (if (isVideo) 0xE0L..0xEFL else 0xC0L..0xDFL) || byte(pos + 7) and 0x80 == 0L) continue
            val pts = ((byte(pos + 9) and 0x0E) shl 29) or (byte(pos + 10) shl 22) or ((byte(pos + 11) and 0xFE) shl 14) or
                (byte(pos + 12) shl 7) or (byte(pos + 13) shr 1)
            minPts = minOf(minPts, pts)
        }
        return if (minPts == Long.MAX_VALUE) null else minPts / 90.0
    }
}
