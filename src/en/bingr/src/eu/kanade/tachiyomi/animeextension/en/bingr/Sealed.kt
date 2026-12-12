package eu.kanade.tachiyomi.animeextension.en.bingr

import android.util.Base64

/**
 * Decodes the `v1.` payloads the site's player reads its servers and streams from: base64url of a
 * 12-byte nonce followed by JSON XORed with an sfc32 keystream seeded from the nonce.
 */
object Sealed {
    private const val PREFIX = "v1."
    private const val KEY = "vY7#qL2!mZ9@wK4\$"

    fun open(payload: String): String {
        require(payload.startsWith(PREFIX)) { "Unexpected stream data" }
        val raw = Base64.decode(payload.substring(PREFIX.length), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val nonce = raw.copyOfRange(0, 12)
        val data = raw.copyOfRange(12, raw.size)

        val (s0, s1, s2, s3) = seeds(nonce)
        var a = s0
        var b = s1
        var c = s2
        var counter = s3
        var word = 0
        for (i in data.indices) {
            if (i and 3 == 0) {
                var t = a + b
                a = b xor (b ushr 9)
                b = c + (c shl 3)
                c = (c shl 21) or (c ushr 11)
                counter += 1
                t += counter
                c += t
                word = t
            }
            data[i] = (data[i].toInt() xor ((word ushr ((i and 3) * 8)) and 0xFF)).toByte()
        }
        return data.decodeToString()
    }

    private fun seeds(nonce: ByteArray): List<Int> = List(4) { n ->
        var h = 0x811c9dc5.toInt() xor (0x9e3779b9.toInt() * n)
        KEY.forEach { h = (h xor it.code) * FNV_PRIME }
        nonce.forEach { h = (h xor (it.toInt() and 0xFF)) * FNV_PRIME }
        h
    }

    private const val FNV_PRIME = 0x1000193
}
