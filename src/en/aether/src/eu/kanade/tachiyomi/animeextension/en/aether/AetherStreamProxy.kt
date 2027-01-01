package eu.kanade.tachiyomi.animeextension.en.aether

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.zip.Inflater
import kotlin.math.abs

/**
 * Local loopback proxy modeled after SettlarProxy (AniPM) and PngStream (RouVideo).
 * Rewrites HLS playlists to local .ts URLs, decodes standard PNG IDAT + scanline filters
 * (None/Sub/Up/Average/Paeth), and unwraps the 12-byte `FLYX` header to serve clean MPEG-TS.
 */
class AetherStreamProxy(
    private val client: OkHttpClient,
    private val baseHeaders: Headers,
) : NanoHTTPD("127.0.0.1", 0) {

    fun manifestUrl(url: String): String = "http://127.0.0.1:$listeningPort/playlist.m3u8?url=${URLEncoder.encode(url, "UTF-8")}"

    private fun segmentUrl(url: String): String = "http://127.0.0.1:$listeningPort/segment.ts?url=${URLEncoder.encode(url, "UTF-8")}"

    override fun handle(session: IHTTPSession): Response {
        val targetUrl = session.parameters["url"]?.firstOrNull()
            ?: return newFixedLengthResponse(Status.BAD_REQUEST, "text/plain", "Missing url")

        return try {
            val response = client.newCall(
                Request.Builder().url(targetUrl).headers(baseHeaders).build(),
            ).execute()

            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                return newFixedLengthResponse(
                    Status.lookup(code) ?: Status.INTERNAL_ERROR,
                    "text/plain",
                    "Upstream HTTP $code",
                )
            }

            val contentType = response.header("Content-Type").orEmpty()
            val isManifest = targetUrl.toHttpUrl().encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                contentType.contains("mpegurl", ignoreCase = true)

            if (isManifest) {
                val text = response.body.string()
                response.close()
                newFixedLengthResponse(
                    Status.OK,
                    "application/vnd.apple.mpegurl",
                    rewriteManifest(text, targetUrl),
                )
            } else {
                val bytes = response.body.bytes()
                response.close()
                val slice = unwrapPngFlySegment(bytes)
                if (slice != null) {
                    newFixedLengthResponse(
                        Status.OK,
                        "video/mp2t",
                        ByteArrayInputStream(slice.data, slice.offset, slice.length),
                        slice.length.toLong(),
                    )
                } else {
                    newFixedLengthResponse(
                        Status.OK,
                        "video/mp2t",
                        ByteArrayInputStream(bytes),
                        bytes.size.toLong(),
                    )
                }
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Status.INTERNAL_ERROR, "text/plain", e.toString())
        }
    }

    private class ByteSlice(val data: ByteArray, val offset: Int, val length: Int)

    private fun unwrapPngFlySegment(data: ByteArray): ByteSlice? {
        if (data.size < 33 || !startsWithPngSignature(data)) return null

        var width = 0
        var height = 0
        var bpp = 0
        val idat = ByteArrayOutputStream(data.size)
        var pos = 8
        while (pos + 8 <= data.size) {
            val chunkLen = readIntBE(data, pos)
            if (chunkLen < 0 || pos + 12 + chunkLen > data.size) break
            val c0 = data[pos + 4]
            val c1 = data[pos + 5]
            val c2 = data[pos + 6]
            val c3 = data[pos + 7]
            when {
                c0 == 'I'.code.toByte() && c1 == 'H'.code.toByte() && c2 == 'D'.code.toByte() && c3 == 'R'.code.toByte() && chunkLen >= 13 -> {
                    width = readIntBE(data, pos + 8)
                    height = readIntBE(data, pos + 12)
                    val bitDepth = data[pos + 16].toInt() and 0xFF
                    val colorType = data[pos + 17].toInt() and 0xFF
                    if (bitDepth != 8) return null
                    bpp = when (colorType) {
                        0 -> 1
                        2 -> 3
                        3 -> 1
                        4 -> 2
                        6 -> 4
                        else -> return null
                    }
                }
                c0 == 'I'.code.toByte() && c1 == 'D'.code.toByte() && c2 == 'A'.code.toByte() && c3 == 'T'.code.toByte() -> {
                    idat.write(data, pos + 8, chunkLen)
                }
                c0 == 'I'.code.toByte() && c1 == 'E'.code.toByte() && c2 == 'N'.code.toByte() && c3 == 'D'.code.toByte() -> {
                    break
                }
            }
            pos += 12 + chunkLen
        }

        if (width <= 0 || height <= 0 || bpp <= 0) return null
        val compressed = idat.toByteArray()
        if (compressed.isEmpty()) return null

        val inflated = inflateZlib(compressed) ?: return null
        val pixels = unfilterPng(inflated, width, height, bpp) ?: return null

        if (pixels.size < FLY_HEADER_SIZE) return null
        val isFly = pixels[0] == 'F'.code.toByte() &&
            pixels[1] == 'L'.code.toByte() &&
            pixels[2] == 'Y'.code.toByte()
        if (!isFly) return null

        val declaredLen = readIntBE(pixels, 8)
        if (declaredLen > 0 && FLY_HEADER_SIZE + declaredLen <= pixels.size) {
            return ByteSlice(pixels, FLY_HEADER_SIZE, declaredLen)
        }
        return null
    }

    private fun unfilterPng(raw: ByteArray, width: Int, height: Int, bpp: Int): ByteArray? {
        val rowBytes = width * bpp
        val stride = rowBytes + 1
        if (raw.size < height * stride) return null

        val out = ByteArray(height * rowBytes)
        for (row in 0 until height) {
            val srcRow = row * stride
            val dstRow = row * rowBytes
            val filter = raw[srcRow].toInt() and 0xFF
            val prevRow = dstRow - rowBytes
            when (filter) {
                0 -> System.arraycopy(raw, srcRow + 1, out, dstRow, rowBytes)
                1 -> {
                    for (i in 0 until rowBytes) {
                        val a = if (i >= bpp) out[dstRow + i - bpp].toInt() and 0xFF else 0
                        out[dstRow + i] = ((raw[srcRow + 1 + i].toInt() and 0xFF) + a).toByte()
                    }
                }
                2 -> {
                    for (i in 0 until rowBytes) {
                        val b = if (row > 0) out[prevRow + i].toInt() and 0xFF else 0
                        out[dstRow + i] = ((raw[srcRow + 1 + i].toInt() and 0xFF) + b).toByte()
                    }
                }
                3 -> {
                    for (i in 0 until rowBytes) {
                        val a = if (i >= bpp) out[dstRow + i - bpp].toInt() and 0xFF else 0
                        val b = if (row > 0) out[prevRow + i].toInt() and 0xFF else 0
                        out[dstRow + i] = ((raw[srcRow + 1 + i].toInt() and 0xFF) + ((a + b) ushr 1)).toByte()
                    }
                }
                4 -> {
                    for (i in 0 until rowBytes) {
                        val a = if (i >= bpp) out[dstRow + i - bpp].toInt() and 0xFF else 0
                        val b = if (row > 0) out[prevRow + i].toInt() and 0xFF else 0
                        val c = if (row > 0 && i >= bpp) out[prevRow + i - bpp].toInt() and 0xFF else 0
                        out[dstRow + i] = ((raw[srcRow + 1 + i].toInt() and 0xFF) + paeth(a, b, c)).toByte()
                    }
                }
                else -> return null
            }
        }
        return out
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun inflateZlib(input: ByteArray): ByteArray? = runCatching {
        val inflater = Inflater()
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, count)
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }.getOrNull()

    private fun startsWithPngSignature(data: ByteArray): Boolean = PNG_SIGNATURE.indices.all { data[it] == PNG_SIGNATURE[it] }

    private fun readIntBE(data: ByteArray, offset: Int): Int = ((data[offset].toInt() and 0xFF) shl 24) or
        ((data[offset + 1].toInt() and 0xFF) shl 16) or
        ((data[offset + 2].toInt() and 0xFF) shl 8) or
        (data[offset + 3].toInt() and 0xFF)

    private fun rewriteManifest(text: String, parentUrl: String): String = text.lineSequence().joinToString("\n") { rawLine ->
        val line = rawLine.trim()
        when {
            line.isEmpty() -> ""
            line.startsWith("#") -> URI_REGEX.replace(line) { match ->
                val resolved = resolveUrl(parentUrl, match.groupValues[1])
                "URI=\"${manifestUrl(resolved)}\""
            }
            else -> {
                val resolved = resolveUrl(parentUrl, line)
                if (resolved.contains(".m3u8", ignoreCase = true)) {
                    manifestUrl(resolved)
                } else {
                    segmentUrl(resolved)
                }
            }
        }
    }

    private fun resolveUrl(base: String, ref: String): String = base.toHttpUrl().resolve(ref)?.toString() ?: ref

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private const val FLY_HEADER_SIZE = 12
        private val URI_REGEX = Regex("""URI="([^"]+)"""")
    }
}
