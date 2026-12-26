package eu.kanade.tachiyomi.animeextension.en.lunar

import android.util.Base64
import kotlin.experimental.xor

/** The API scrambles its stream urls: url-safe base64 over a XOR with a repeating key. */
object StreamCipher {

    fun decode(encoded: String, key: ByteArray): String {
        val bytes = Base64.decode(encoded, Base64.URL_SAFE)
        return String(ByteArray(bytes.size) { bytes[it] xor key[it % key.size] })
    }

    /** Works out the key from a scrambled url whose ending is known, or null when they don't fit. */
    fun recoverKey(encoded: String, urlEnd: String): ByteArray? {
        val bytes = Base64.decode(encoded, Base64.URL_SAFE)
        val known = urlEnd.toByteArray()
        val offset = bytes.size - known.size
        if (offset < 0) return null

        val keyStream = ByteArray(known.size) { bytes[offset + it] xor known[it] }
        val period = (1..keyStream.size / 2).firstOrNull { period ->
            (period until keyStream.size).all { keyStream[it] == keyStream[it - period] }
        } ?: return null
        return ByteArray(period) { keyStream[Math.floorMod(it - offset, period)] }
    }
}
