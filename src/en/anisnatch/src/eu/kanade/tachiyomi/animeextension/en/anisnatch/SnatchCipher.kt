package eu.kanade.tachiyomi.animeextension.en.anisnatch

import android.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * The site's api cipher: a request body is base64'd, hex'd and shifted through an alphabet the
 * home page hands out, then split into shuffled chunks; the answer is gzip, xor'd with a key sent
 * along, after a marker.
 */
class SnatchCipher(private val alphabet: String, private val marker: ByteArray) {

    class Payload(val body: String, val authenticator: String)

    fun encode(json: String): Payload {
        val chunks = str2enc(json).chunked(CHUNK_SIZE).withIndex().shuffled()
        val token = str2enc((now() + TOKEN_AHEAD).toString())
        val authenticator = token.sumOf { it.code }.toString()
        val body = buildJsonObject {
            put("data", JsonArray(chunks.map { JsonPrimitive(it.value) }))
            put("key", JsonArray(chunks.map { JsonPrimitive(it.index) }))
            put("token", JsonPrimitive(token))
            put("authenticator", JsonPrimitive(authenticator))
        }
        return Payload(body.toString(), authenticator)
    }

    /** Null when the marker is missing: the alphabet changed. */
    fun decode(bytes: ByteArray, authenticator: String): String? {
        val start = bytes.indexOf(marker).takeIf { it >= 0 } ?: return null
        val key = authenticator.toByteArray()
        val data = ByteArray(bytes.size - start - marker.size) { i ->
            (bytes[start + marker.size + i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return GZIPInputStream(ByteArrayInputStream(data)).use { String(it.readBytes()) }
    }

    private fun str2enc(input: String): String {
        val hex = Base64.encodeToString(input.toByteArray(), Base64.NO_WRAP)
            .toList().joinToString("") { it.code.toString(16).padStart(2, '0') }
        val passes = (System.currentTimeMillis() % 10 + 1).toInt()
        val combined = "${shift(hex, passes)}strSMCconvert$passes"
        return (1..10).asSequence().map { shift(combined, it) }.firstOrNull { "strSMCconv" !in it }
            ?: shift(combined, 1)
    }

    private fun shift(input: String, passes: Int): String {
        var result = input
        repeat(passes) {
            result = result.map { c ->
                val pos = alphabet.indexOf(c)
                if (pos == -1) c else alphabet[(pos + SHIFT) % alphabet.length]
            }.joinToString("").reversed()
        }
        return result
    }

    private fun ByteArray.indexOf(needle: ByteArray): Int = (0..size - needle.size).firstOrNull { i ->
        needle.indices.all { this[i + it] == needle[it] }
    } ?: -1

    companion object {
        private const val CHUNK_SIZE = 25
        private const val SHIFT = 5
        private const val TOKEN_AHEAD = 500

        /** The api expects the clock a minute ahead. */
        fun now() = System.currentTimeMillis() / 1000 + 60
    }
}
