package aniyomi.lib.playlistutils

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsMasterPlaylistTest {

    private val flixMaster = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",LANGUAGE="jpn",NAME="Native",DEFAULT=YES,AUTOSELECT=YES,URI="../stream/audio/native.m3u8?token=abc"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",LANGUAGE="eng",NAME="English",DEFAULT=NO,AUTOSELECT=YES,URI="../stream/audio/english.m3u8?token=abc"
        #EXT-X-STREAM-INF:BANDWIDTH=5184000,RESOLUTION=1920x1080,AUDIO="audio",CODECS="avc1.64001f,mp4a.40.2"
        ../stream/video.m3u8?token=abc
        #EXT-X-STREAM-INF:BANDWIDTH=1024000,RESOLUTION=854x480,AUDIO="audio",CODECS="avc1.64001f,mp4a.40.2"
        ../stream/video-480p.m3u8?token=abc
    """.trimIndent()

    @Test
    fun `builds single-variant master playlist with video before media and requested default audio`() {
        val variants = parseHlsMasterPlaylist("https://cdn.example.com/hls/master.m3u8", flixMaster)
        assertNotNull(variants)
        assertEquals(2, variants!!.size)

        val hd = variants[0]
        assertTrue(hd.needsMasterPlaylist)

        val dubMaster = hd.buildMasterPlaylist { it.lang.contains("eng", true) }!!
        val lines = dubMaster.trim().lines()
        assertEquals("#EXTM3U", lines[0])
        assertEquals("#EXT-X-VERSION:3", lines[1])
        assertEquals(
            "#EXT-X-STREAM-INF:BANDWIDTH=5184000,RESOLUTION=1920x1080,AUDIO=\"audio\",CODECS=\"avc1.64001f,mp4a.40.2\"",
            lines[2],
        )
        assertEquals("https://cdn.example.com/stream/video.m3u8?token=abc", lines[3])
        assertEquals(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",LANGUAGE=\"eng\",NAME=\"English\",DEFAULT=YES,AUTOSELECT=YES,URI=\"https://cdn.example.com/stream/audio/english.m3u8?token=abc\"",
            lines[4],
        )
        assertEquals(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",LANGUAGE=\"jpn\",NAME=\"Native\",DEFAULT=NO,AUTOSELECT=YES,URI=\"https://cdn.example.com/stream/audio/native.m3u8?token=abc\"",
            lines[5],
        )
        assertFalse(dubMaster.contains("video-480p.m3u8"))
    }

    @Test
    fun `preserves non-http schemes and signed absolute urls byte-for-byte`() {
        val signedUrl = "https://cdn.example.com/v/1080.m3u8?sig=a%2Fb+c&e=1"
        val master = "\uFEFF" + """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-START:TIME-OFFSET=12.5,PRECISE=YES
            #EXT-X-SESSION-KEY:METHOD=AES-128,URI="data:text/plain;base64,AAEC"
            #EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI="skd://key",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXT-X-SESSION-DATA:DATA-ID="id",URI="urn:uuid:1234"
            #EXT-X-SESSION-KEY:METHOD=AES-128,URI="keys/rel.bin"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="JP",URI="https://cdn.example.com/a.m3u8?sig=x%2Fy+z"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,AUDIO="aud",CLOSED-CAPTIONS=NONE
            $signedUrl
        """.trimIndent().replace("\n", "\r\n")

        val variants = parseHlsMasterPlaylist("https://cdn.example.com/a/master.m3u8", master)!!
        val built = variants[0].buildMasterPlaylist()!!
        assertTrue(built.contains("""URI="data:text/plain;base64,AAEC""""))
        assertTrue(built.contains("""URI="skd://key""""))
        assertTrue(built.contains("""URI="urn:uuid:1234""""))
        assertTrue(built.contains("""URI="https://cdn.example.com/a/keys/rel.bin""""))
        assertTrue(built.contains("""URI="https://cdn.example.com/a.m3u8?sig=x%2Fy+z""""))
        assertTrue(built.contains(signedUrl))
    }

    @Test
    fun `defaultAudio rewrites attributes without touching quoted values and appends missing DEFAULT or AUTOSELECT`() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Japanese (DEFAULT=YES)",DEFAULT=YES,AUTOSELECT=YES,URI="https://cdn.example.com/jp.m3u8?DEFAULT=YES&AUTOSELECT=NO"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",URI="https://cdn.example.com/en.m3u8?DEFAULT=NO"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,AUDIO="aud"
            vid.m3u8
        """.trimIndent()

        val variant = parseHlsMasterPlaylist("https://cdn.example.com/master.m3u8", master)!!.single()
        val dubMaster = variant.buildMasterPlaylist { it.lang == "English" }!!

        assertTrue(dubMaster.contains("""NAME="English",URI="https://cdn.example.com/en.m3u8?DEFAULT=NO",DEFAULT=YES,AUTOSELECT=YES"""))
        assertTrue(dubMaster.contains("""NAME="Japanese (DEFAULT=YES)",DEFAULT=NO,AUTOSELECT=YES,URI="https://cdn.example.com/jp.m3u8?DEFAULT=YES&AUTOSELECT=NO""""))

        // When defaultAudio matches nothing, preserve the original rendition order and attributes.
        val untouched = variant.buildMasterPlaylist { false }!!
        assertTrue(untouched.contains("""NAME="Japanese (DEFAULT=YES)",DEFAULT=YES,AUTOSELECT=YES"""))
    }

    @Test
    fun `falls back on mismatched or unreferenced audio group without muting`() {
        val broken = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="JP",DEFAULT=YES,URI="jp.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="EN",URI="en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,AUDIO="typo",SUBTITLES="subs"
            vid.m3u8
        """.trimIndent()

        val variant = parseHlsMasterPlaylist("https://cdn.example.com/master.m3u8", broken)!!.single()
        val built = variant.buildMasterPlaylist()!!
        assertTrue(built.contains("""AUDIO="audio""""))
        assertFalse(built.contains("""AUDIO="typo""""))
        assertTrue(built.contains("https://cdn.example.com/jp.m3u8"))
        assertTrue(built.contains("https://cdn.example.com/en.m3u8"))
    }

    @Test
    fun `skips interceptor for plain muxed variants and ignores EXT-X-DEFINE`() {
        val muxedMaster = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-DEFINE:NAME="x",VALUE="1"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
            720p/index.m3u8
        """.trimIndent()

        val variants = parseHlsMasterPlaylist("https://cdn.example.com/master.m3u8", muxedMaster)!!
        assertTrue(variants.none { it.needsMasterPlaylist })
    }

    @Test
    fun `HlsMasterStreamInterceptor handles GET, HEAD, 404, and LRU eviction`() {
        val interceptor = HlsMasterStreamInterceptor()
        val variants = parseHlsMasterPlaylist("https://cdn.example.com/hls/master.m3u8", flixMaster)!!
        val filtered = variants[0].buildMasterPlaylist { it.lang.contains("eng", true) }!!
        val syntheticUrl = interceptor.register(filtered)

        assertTrue(interceptor.handles(syntheticUrl.toHttpUrl()))
        // Expired/unknown synthetic URLs still match handles() so intercept() returns 404 instead of hitting DNS.
        assertTrue(interceptor.handles("https://hls.invalid/unknown/master.m3u8".toHttpUrl()))
        assertFalse(interceptor.handles("https://cdn.example.com/hls/master.m3u8".toHttpUrl()))

        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> interceptor.intercept(chain) }
            .build()

        client.newCall(Request.Builder().url(syntheticUrl).build()).execute().use { res ->
            assertEquals(200, res.code)
            assertEquals("application/vnd.apple.mpegurl", res.header("Content-Type"))
            assertEquals(filtered, res.body.string())
        }

        client.newCall(Request.Builder().url(syntheticUrl).head().build()).execute().use { res ->
            assertEquals(200, res.code)
            assertNull(res.header("Content-Length"))
            assertEquals("", res.body.string())
        }

        client.newCall(Request.Builder().url("https://hls.invalid/missing/master.m3u8").head().build()).execute().use { res ->
            assertEquals(404, res.code)
            assertEquals("", res.body.string())
        }

        // Fill past MAX_PLAYLISTS to evict the earliest entry.
        repeat(HlsMasterStreamInterceptor.MAX_PLAYLISTS + 1) { i ->
            interceptor.register("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=${i + 1}\nhttps://cdn.example.com/$i.m3u8\n")
        }
        client.newCall(Request.Builder().url(syntheticUrl).build()).execute().use { res ->
            assertEquals(404, res.code)
        }
    }
}
