package keiyoushi.source.stream

import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class MpvStreamUrlTest {
    private fun roundTrip(url: String, id: Int = 7) {
        val target = url.toHttpUrl()
        val encoded = MpvStreamUrl.encode(target, id)!!
        assertTrue(encoded, encoded.startsWith("okhttp://kp"))
        assertEquals(target to id, MpvStreamUrl.decode(encoded))
        // What Animiru fetches when it downloads the url
        val fetched = encoded.replace("okhttp://", "https://").toHttpUrl()
        assertEquals(target, MpvStreamUrl.fromFetched(fetched))
    }

    @Test
    fun `round trips urls`() {
        roundTrip("https://cdn.example.com/hls/master.m3u8?token=a%2Fb&x=1")
        roundTrip("https://cdn.example.com/")
        roundTrip("https://cdn.example.com:8443/a/b/seg%20one.ts")
        roundTrip("http://cdn.example.com/v.mp4")
        roundTrip("http://cdn.example.com:8080/v.mp4")
        roundTrip("http://cdn.example.com:443/v.mp4")
        roundTrip("https://cdn.example.com:80/v.mp4")
        roundTrip("https://[2001:db8::1]:8443/v.mp4#t=1")
    }

    @Test
    fun `keeps the marker through relative urls`() {
        val playlist = MpvStreamUrl.encode("https://cdn.example.com/hls/index.m3u8?t=1".toHttpUrl(), 3)!!
        // How mpv resolves a relative segment: against the playlist url, userinfo included
        val segment = playlist.substringBeforeLast('/') + "/seg-1.ts"
        assertEquals("https://cdn.example.com/hls/seg-1.ts".toHttpUrl() to 3, MpvStreamUrl.decode(segment))
    }

    @Test
    fun `leaves other urls alone`() {
        assertNull(MpvStreamUrl.encode("https://user:pass@cdn.example.com/v.mp4".toHttpUrl(), 1))
        assertNull(MpvStreamUrl.decode("https://cdn.example.com/v.mp4"))
        assertNull(MpvStreamUrl.fromFetched("https://cdn.example.com/v.mp4".toHttpUrl()))
        assertNull(MpvStreamUrl.fromFetched("https://user@cdn.example.com/v.mp4".toHttpUrl()))
        // No marker: plain https
        assertEquals("https://cdn.example.com/v.mp4".toHttpUrl() to null, MpvStreamUrl.decode("okhttp://cdn.example.com/v.mp4"))
    }

    @Test
    fun `reuses and drops header ids`() {
        val headers = StreamHeaders(capacity = 2)
        val a = headers.idOf(headersOf("Referer", "a"))
        assertEquals(a, headers.idOf(headersOf("Referer", "a")))
        val b = headers.idOf(headersOf("Referer", "b"))
        headers.idOf(headersOf("Referer", "c"))
        assertNull(headers[a])
        assertEquals(headersOf("Referer", "b"), headers[b])
    }
}

class OkHttpMpvStreamTest {
    private val video = ByteArray(1000) { it.toByte() }
    private val requests = mutableListOf<Pair<HttpUrl, String?>>()

    private fun client(ranges: Boolean = true, dropFirstAt: Int? = null, maxRange: Int = Int.MAX_VALUE, files: Map<String, Pair<String, ByteArray>> = emptyMap()) = OkHttpClient.Builder()
        .addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                val range = request.header("Range")
                requests += request.url to range
                val (type, bytes) = files[request.url.encodedPath] ?: ("video/mp4" to video)
                val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                if (ranges && from != null) {
                    val end = minOf(bytes.size.toLong(), from.toLong() + maxRange).toInt()
                    builder.code(206)
                        .header("Content-Range", "bytes $from-${end - 1}/${bytes.size}")
                        .body(bytes.copyOfRange(from, end).toResponseBody(type.toMediaType()))
                } else if (dropFirstAt != null && requests.size == 1) {
                    val source = object : ForwardingSource(Buffer().write(bytes, 0, dropFirstAt)) {
                        override fun read(sink: Buffer, byteCount: Long) = super.read(sink, byteCount).also { if (it < 0) throw IOException("unexpected end of stream") }
                    }
                    builder.code(200).body(source.buffer().asResponseBody(type.toMediaType(), bytes.size.toLong()))
                } else {
                    builder.code(if (request.url.encodedPath == "/missing") 404 else 200)
                        .body(bytes.toResponseBody(type.toMediaType()))
                }
                builder.build()
            },
        )
        .build()

    private fun stream(client: OkHttpClient, path: String = "/v.mp4") = OkHttpMpvStream(
        client,
        "https://cdn.example.com$path".toHttpUrl(),
        headersOf("Referer", "https://example.com/"),
    ) { url -> if (url.host == "cdn.example.com") MpvStreamUrl.encode(url, 1)!! else url.toString() }

    private fun OkHttpMpvStream.readAll(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteBuffer.allocateDirect(64)
        while (true) {
            buffer.clear()
            val count = read(buffer)
            if (count == 0) break
            buffer.flip()
            out.write(ByteArray(count).also { buffer.get(it) })
        }
        return out.toByteArray()
    }

    @Test
    fun `reads and seeks with ranges`() {
        val stream = stream(client())
        assertEquals(1000L, stream.size())
        assertEquals(400L, stream.seek(400))
        assertEquals(video.copyOfRange(400, 1000).toList(), stream.readAll().toList())
        assertEquals(1000L, stream.seek(1000))
        assertEquals(0, stream.read(ByteBuffer.allocate(16)))
        assertEquals(listOf<String?>(null, "bytes=400-"), requests.map { it.second })
        stream.close()
    }

    @Test
    fun `seeks without range support`() {
        val stream = stream(client(ranges = false))
        assertEquals(990L, stream.seek(990))
        assertEquals(video.copyOfRange(990, 1000).toList(), stream.readAll().toList())
    }

    @Test
    fun `serves a rewritten playlist from memory`() {
        val playlist = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/key.bin\"\nseg-1.ts\nhttps://other.example.com/seg-2.ts\n"
        val stream = stream(client(files = mapOf("/hls/index.m3u8" to ("application/vnd.apple.mpegurl" to playlist.toByteArray()))), "/hls/index.m3u8")
        val expected = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"okhttp://kps1@cdn.example.com/key.bin\"\n" +
            "okhttp://kps1@cdn.example.com/hls/seg-1.ts\nhttps://other.example.com/seg-2.ts\n"
        assertEquals(expected, String(stream.readAll()))
        assertEquals(expected.length.toLong(), stream.size())
        assertEquals(0L, stream.seek(0))
        assertEquals(expected, String(stream.readAll()))
        assertEquals(1, requests.size)
    }

    @Test(expected = IOException::class)
    fun `fails to read an error response`() {
        stream(client(), "/missing").read(ByteBuffer.allocate(16))
    }

    @Test
    fun `requests nothing until read`() {
        val stream = stream(client())
        assertEquals(400L, stream.seek(400))
        assertTrue(requests.isEmpty())
        assertEquals(video.copyOfRange(400, 1000).toList(), stream.readAll().toList())
        assertEquals(listOf<String?>("bytes=400-"), requests.map { it.second })
        assertEquals(1000L, stream.size())
    }

    @Test
    fun `requests the rest after a dropped connection`() {
        val stream = stream(client(dropFirstAt = 600))
        assertEquals(video.toList(), stream.readAll().toList())
        assertEquals(listOf(null, "bytes=600-"), requests.map { it.second })
    }

    @Test
    fun `requests the rest of a shortened range`() {
        val stream = stream(client(maxRange = 250))
        stream.seek(400)
        assertEquals(video.copyOfRange(400, 1000).toList(), stream.readAll().toList())
        assertEquals(listOf<String?>("bytes=400-", "bytes=650-", "bytes=900-"), requests.map { it.second })
    }

    @Test
    fun `keeps relative dash paths as they are`() {
        val manifest = """<MPD><SegmentTemplate media="seg%20one.m4s"/></MPD>"""
        val stream = stream(client(files = mapOf("/v.mpd" to ("application/dash+xml" to manifest.toByteArray()))), "/v.mpd")
        assertEquals(manifest, String(stream.readAll()))
    }

    @Test
    fun `rewrites a playlist first read at an offset`() {
        val playlist = "#EXTM3U\nseg-1.ts\n"
        val stream = stream(client(files = mapOf("/index.m3u8" to ("application/vnd.apple.mpegurl" to playlist.toByteArray()))), "/index.m3u8")
        stream.seek(8)
        assertEquals("okhttp://kps1@cdn.example.com/seg-1.ts\n", String(stream.readAll()))
    }

    @Test(expected = IOException::class)
    fun `fails reads after cancel`() {
        val stream = stream(client())
        stream.cancel()
        stream.read(ByteBuffer.allocate(16))
    }
}
