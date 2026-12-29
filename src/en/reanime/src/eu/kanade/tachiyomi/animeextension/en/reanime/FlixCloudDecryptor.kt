package eu.kanade.tachiyomi.animeextension.en.reanime

import keiyoushi.lib.cryptoaes.CryptoAES
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

/**
 * Decrypts the stream url of a flixcloud embed page.
 *
 * The page's data has a random seed that the names of the other fields are derived from. The AES key
 * is split between the page, the token api and a small wasm module, see [FlixCloudWasm].
 */
class FlixCloudDecryptor(private val data: JsonObject) {

    private val seed = data.string("obfuscation_seed")
    private val names = hashRounds(seed)
    private val wasm = FlixCloudWasm(data.bytes("w_payload"))

    /** Path of the stream in flixcloud's m3u8 api. */
    val token = data.string("${names.substring(48, 64)}_${names.substring(56, 64)}")

    /** Key the stream's playlists are XORed with, see [decryptPlaylist]. */
    val playlistKey: ByteArray get() = wasm.playlistKey

    /** The master playlist url in the m3u8 api's [response] for [token]. */
    fun decryptStreamUrl(response: JsonObject): String {
        val crypto = data.getValue("obfuscated_crypto_data").jsonObject
            .getValue("cd_${names.substring(24, 32)}").jsonObject
            .getValue("ad_${names.substring(32, 40)}").jsonArray.first().jsonObject
            .getValue("od_${names.substring(40, 48)}").jsonObject
        val iv = crypto.bytes("ivf_${names.substring(16, 24)}")
        val pageNames = hashRounds(names)

        val secret = wasm.combineKey(
            crypto.bytes("kf_${names.substring(8, 16)}"),
            data.bytes("${pageNames.substring(0, 16)}_${pageNames.substring(16, 24)}"),
            response.bytes(sha256("${token}key").take(10)),
            seed.take(8).toLong(16).toInt(),
        )
        val key = pbkdf2(secret, seed.toByteArray()).xorWith(seed.toByteArray())

        val url = CryptoAES.decrypt(
            response.string(sha256("${token}vid").take(10)),
            sha256Bytes(key),
            iv,
        )
        check(url.startsWith("http")) { "Failed to decrypt the stream url" }
        return url
    }

    companion object {
        private const val PBKDF2_ITERATIONS = 1000
        private const val HMAC = "HmacSHA256"

        /** Runs in an interceptor, where OkHttp only expects an [IOException]. */
        fun decryptPlaylist(playlist: String, key: ByteArray): String {
            if (playlist.startsWith("#EXTM3U")) return playlist
            return playlist.decodeBase64()?.toByteArray()?.xorWith(key)?.decodeToString()
                ?.takeIf { it.startsWith("#EXTM3U") }
                ?: throw IOException("Failed to decrypt the playlist")
        }

        private fun hashRounds(value: String) = (0 until 3).fold(value) { hash, round -> sha256("$hash$round") }

        private fun sha256(value: String) = value.encodeUtf8().sha256().hex()

        private fun sha256Bytes(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)

        /** First block only, all a 256-bit key needs. PBEKeySpec only takes text passwords, [secret] is binary. */
        private fun pbkdf2(secret: ByteArray, salt: ByteArray): ByteArray {
            val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(secret, HMAC)) }
            var block = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
            val key = block.copyOf()
            repeat(PBKDF2_ITERATIONS - 1) {
                block = mac.doFinal(block)
                for (i in key.indices) key[i] = key[i] xor block[i]
            }
            return key
        }

        private fun ByteArray.xorWith(key: ByteArray) = ByteArray(size) { this[it] xor key[it % key.size] }

        private fun JsonObject.string(name: String) = getValue(name).jsonPrimitive.content

        private fun JsonObject.bytes(name: String) = string(name).decodeBase64()?.toByteArray() ?: error("$name isn't base64")
    }
}
