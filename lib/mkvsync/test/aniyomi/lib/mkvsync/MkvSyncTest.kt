package aniyomi.lib.mkvsync

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.milliseconds

class MkvSyncTest {
    private val headers = Headers.headersOf()
    private val files = mutableMapOf<String, ByteArray>()
    private var stalled = ""
    private var failBefore = 0

    /** Serves [files], with Range support. */
    private val server = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val request = chain.request()
            val file = files[request.url.encodedPath]
            val range = request.header("Range")?.substringAfter('=')?.split('-')
            val from = range?.get(0)?.toInt() ?: 0
            if (from < failBefore) throw IOException("dropped")
            val to = minOf(range?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE, (file?.size ?: 0) - 1)
            val data = file?.copyOfRange(from, to + 1) ?: ByteArray(0)
            val body = if (request.url.encodedPath == stalled) Stalled().buffer() else Buffer().write(data)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("")
                .code(if (file == null) 404 else if (range == null) 200 else 206)
                .apply { if (range != null) header("Content-Range", "bytes $from-$to/${file?.size}") }
                .body(body.asResponseBody("video/x-matroska".toMediaType(), data.size.toLong()))
                .build()
        },
    ).build()

    private class Stalled : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            Thread.sleep(3_000)
            return -1
        }

        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    private val sync = MkvSyncInterceptor(server)
    private val player = OkHttpClient.Builder().addInterceptor(sync).build()

    // ---- MKV

    private fun element(id: Long, body: ByteArray, sized: Boolean = true): ByteArray {
        val idBytes = Buffer().writeLong(id).readByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return idBytes + Buffer().writeInt(0x10000000 or if (sized) body.size else 0x0FFFFFFF).readByteArray() + body
    }

    private fun number(id: Long, value: Int) = element(id, Buffer().writeInt(value).readByteArray())

    private fun track(number: Int, type: Int, language: String) = element(
        Ebml.TRACK_ENTRY,
        number(Ebml.TRACK_NUMBER, number) + number(Ebml.TRACK_TYPE, type) + element(Ebml.LANGUAGE, language.toByteArray()),
    )

    // The payload looks like element ids, so a wrong guess in the middle of a cluster shows
    private fun block(track: Int, time: Int) = Buffer().writeByte(0x80 or track).writeShort(time).writeByte(0)
        .write(byteArrayOf(0xA3.toByte(), 0x84.toByte(), 0x83.toByte(), 0, 0, 0xEC.toByte(), 0x1F, 0x43)).readByteArray()

    /** Video, Japanese and English, with English starting at [english] ms. [checksum] is VOID once patched. */
    private fun mkv(english: Int = 0, checksum: Long = Ebml.CRC32, attachment: Int = 100, sized: Boolean = true): ByteArray {
        val clusters = (0 until 6).map { c ->
            val blocks = (0 until 1000 step 40).map { t ->
                element(Ebml.SIMPLE_BLOCK, block(1, t)) + element(Ebml.SIMPLE_BLOCK, block(2, t)) +
                    element(Ebml.BLOCK_GROUP, element(Ebml.BLOCK, block(3, t + english)))
            }
            val start = element(checksum, ByteArray(4)) + number(Ebml.CLUSTER_TIMESTAMP, c * 1000)
            element(Ebml.CLUSTER, start + blocks.reduce(ByteArray::plus), sized)
        }
        val tracks = element(Ebml.TRACKS, track(1, 1, "und") + track(2, 2, "jpn") + track(3, 2, "eng"))
        val segment = element(Ebml.INFO, number(Ebml.TIMESTAMP_SCALE, 1_000_000)) + tracks +
            element(0x1941A469L, ByteArray(attachment)) + clusters.reduce(ByteArray::plus)
        return element(Ebml.HEADER, ByteArray(10)) + element(Ebml.SEGMENT, segment, sized)
    }

    // ---- HLS

    private fun segment(streamId: Int, ptsMs: Int): ByteArray {
        val pts = ptsMs * 90L
        val pes = byteArrayOf(
            0, 0, 1, streamId.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            (0x21 or (pts shr 29).toInt()).toByte(), (pts shr 22).toByte(), ((pts shr 14).toInt() or 1).toByte(),
            (pts shr 7).toByte(), ((pts shl 1).toInt() or 1).toByte(),
        )
        val packet = (byteArrayOf(0x47, 0x40, 0, 0x10) + pes).copyOf(188)
        return packet + packet + packet + packet
    }

    private fun addHls(english: Int, japanese: Int) {
        val key = ByteArray(16) { it.toByte() }
        files["/hls/key"] = key
        files["/hls/master.m3u8"] = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="ja",NAME="Native",URI="audio/ja.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="en",NAME="English",URI="/hls/audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=900,AUDIO="a"
            missing.m3u8
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9999,BANDWIDTH=100,AUDIO="a"
            video.m3u8
        """.trimIndent().toByteArray()
        files["/hls/video.m3u8"] = "#EXTM3U\n#EXTINF:4,\nvideo.ts".toByteArray()
        files["/hls/audio/ja.m3u8"] = "#EXTM3U\n#EXTINF:4,\nja.ts".toByteArray()
        files["/hls/audio/en.m3u8"] = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"../key\"\n#EXTINF:4,\nen.ts".toByteArray()
        files["/hls/video.ts"] = segment(0xE0, 10_000)
        files["/hls/audio/ja.ts"] = segment(0xC0, 10_000 + japanese)
        files["/hls/audio/en.ts"] = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16).also { it[15] = 7 }))
            doFinal(segment(0xC0, 10_000 + english))
        }
    }

    private fun sync(name: String = "a.mkv", timeout: Int = 5000) = runBlocking {
        sync.sync("https://site.test/$name", headers, timeout.milliseconds) {
            HlsOffsets.probe(server, "https://site.test/hls/master.m3u8", headers)
        }
    }

    private fun play(range: String? = null): Pair<Response, ByteArray> {
        val request = Request.Builder().url("https://site.test/a.mkv").apply { range?.let { header("Range", "bytes=$it") } }.build()
        return player.newCall(request).execute().let { it to it.body.bytes() }
    }

    @Test
    fun `restores the lost offset of the dub only`() {
        addHls(english = 917, japanese = -83)
        files["/a.mkv"] = mkv()
        assertTrue(sync())
        assertArrayEquals(mkv(917, Ebml.VOID), play().second)
    }

    @Test
    fun `moves a late dub back`() {
        addHls(english = 0, japanese = 0)
        files["/a.mkv"] = mkv(english = 917)
        assertTrue(sync())
        assertArrayEquals(mkv(0, Ebml.VOID), play().second)
    }

    @Test
    fun `ignores an offset too large to be true`() {
        addHls(english = 11_000, japanese = 0)
        files["/a.mkv"] = mkv()
        assertFalse(sync())
    }

    @Test
    fun `ignores playlists with byte ranges`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv()
        files["/hls/video.m3u8"] = "#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:752@752\nvideo.ts".toByteArray()
        assertFalse(sync())
    }

    @Test
    fun `finds the tracks behind a large attachment`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv(attachment = 3_000_000)
        assertTrue(sync())
        assertArrayEquals(mkv(917, Ebml.VOID, attachment = 3_000_000), play().second)
    }

    @Test
    fun `leaves a file in sync alone`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv(english = 917)
        assertFalse(sync())
        addHls(english = -42, japanese = -42)
        files["/a.mkv"] = mkv()
        assertFalse(sync())
    }

    @Test
    fun `resumes at any byte`() = resumesAnywhere(sized = true)

    @Test
    fun `resumes at any byte of a file without sizes`() = resumesAnywhere(sized = false)

    private fun resumesAnywhere(sized: Boolean) {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv(sized = sized)
        assertTrue(sync())
        val whole = play().second
        assertArrayEquals(mkv(917, Ebml.VOID, sized = sized), whole)
        checkRanges(whole)
    }

    @Test
    fun `starts in a cluster not served yet`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv()
        assertTrue(sync())
        checkRanges(mkv(917, Ebml.VOID))
    }

    private fun checkRanges(whole: ByteArray) {
        for (from in 1 until whole.size) {
            val to = if (from % 2 == 0) whole.size - 1 else minOf(from + 500, whole.size - 1)
            val (response, body) = play("$from-$to")
            assertEquals("bytes $from-$to/${whole.size}", response.header("Content-Range"))
            assertEquals(to - from + 1L, response.body.contentLength())
            // A range can end within a timestamp or header, which can't be changed then
            val checked = if (to == whole.size - 1) body.size else maxOf(body.size - 4, 0)
            assertEquals(to - from + 1, body.size)
            assertArrayEquals("from $from", whole.copyOfRange(from, from + checked), body.copyOf(checked))
        }
    }

    @Test
    fun `serves the rest when the cluster can't be read again`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv()
        sync()
        val whole = play().second
        failBefore = whole.size / 2
        val body = play("$failBefore-").second
        assertEquals(whole.size - failBefore, body.size)
        assertArrayEquals(whole.takeLast(500).toByteArray(), body.takeLast(500).toByteArray())
    }

    @Test
    fun `goes on after broken data`() {
        addHls(english = 917, japanese = 0)
        // Overwrites the header of the first block of the second cluster
        fun ByteArray.broken() = apply { indices.filter { startsWithCluster(it) }[1].let { at -> repeat(4) { this[at + 8 + 9 + 9 + it] = 0 } } }
        files["/a.mkv"] = mkv().broken()
        assertTrue(sync())
        val body = play().second
        val expected = mkv(917, Ebml.VOID)
        val third = expected.indices.filter { expected.startsWithCluster(it) }[2]
        assertEquals(expected.size, body.size)
        assertArrayEquals(expected.copyOfRange(third, expected.size), body.copyOfRange(third, body.size))
    }

    private fun ByteArray.startsWithCluster(at: Int) = at + 4 <= size && this[at] == 0x1F.toByte() && this[at + 1] == 0x43.toByte() &&
        this[at + 2] == 0xB6.toByte() && this[at + 3] == 0x75.toByte()

    @Test
    fun `serves data after the last element`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv() + ByteArray(5000)
        sync()
        assertArrayEquals(mkv(917, Ebml.VOID) + ByteArray(5000), play().second)
    }

    @Test
    fun `gives up on missing, broken and stalled files`() {
        addHls(english = 917, japanese = 0)
        assertFalse(sync())
        files["/a.mkv"] = ByteArray(5000) { it.toByte() }
        assertFalse(sync())
        files["/a.mkv"] = mkv().copyOf(120)
        assertFalse(sync())
        files["/a.mkv"] = mkv()
        for (path in listOf("/a.mkv", "/hls/video.ts")) {
            stalled = path
            val start = System.nanoTime()
            assertFalse(sync(timeout = 200))
            assertTrue((System.nanoTime() - start) / 1_000_000 < 1500)
        }
        stalled = ""
        files.remove("/hls/audio/en.ts")
        assertFalse(sync())
        val start = System.nanoTime()
        runBlocking {
            assertFalse(sync.sync("https://site.test/a.mkv", headers, 200.milliseconds) { emptyMap<String, Double>().also { Thread.sleep(3_000) } })
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1500)
    }

    @Test
    fun `keeps a correction when checking again fails`() {
        addHls(english = 917, japanese = 0)
        files["/a.mkv"] = mkv()
        assertTrue(sync())
        files.remove("/hls/audio/en.ts")
        assertTrue(sync())
        files.clear()
        assertTrue(sync())
    }

    @Test
    fun `takes a single track without a language as English`() {
        fun shifts(vararg audio: MkvTrack): Map<Int, Int> {
            val tracks = listOf(MkvTrack(1, 1, null, null, 0)) + audio
            return trackShifts(mapOf("eng" to 917.0, "jpn" to 0.0), MkvProbe(1_000_000, tracks, tracks.associate { it.number to 0.0 }))
        }
        assertEquals(mapOf(3 to 917), shifts(MkvTrack(2, 2, "jpn", null, 0), MkvTrack(3, 2, null, null, 0)))
        assertEquals(emptyMap<Int, Int>(), shifts(MkvTrack(2, 2, null, null, 0), MkvTrack(3, 2, null, null, 0)))
    }

    @Test
    fun `matches languages`() {
        assertEquals("eng", audioLanguage("en-US", null))
        assertEquals("fra", audioLanguage("fr", "French Dub"))
        assertEquals("fra", audioLanguage("fre", null))
        assertEquals("deu", audioLanguage("ger", null))
        assertEquals("jpn", audioLanguage("ja", "Native", "https://site.test/dub/ja.m3u8"))
        assertEquals("eng", audioLanguage("und", "English"))
        assertEquals(null, audioLanguage("und", "French Dub"))
        assertEquals("jpn", audioLanguage(null, "Native"))
        assertEquals(null, audioLanguage("und", null))
    }
}
