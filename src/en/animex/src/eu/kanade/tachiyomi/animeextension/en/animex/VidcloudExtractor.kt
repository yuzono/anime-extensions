package eu.kanade.tachiyomi.animeextension.en.animex

import android.util.Base64
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The site's Zoro server. Its player agrees on a key with the gateway (ECDH on P-256), and both
 * sides hide what they send in chunks of PNG images.
 */
class VidcloudExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val playlistUtils: PlaylistUtils,
) {
    private val playerHeaders by lazy {
        headers.newBuilder()
            .set("Referer", "$ORIGIN/")
            .set("Origin", ORIGIN)
            .build()
    }

    suspend fun videosFromUrl(url: String, referer: String, isDub: Boolean): List<Video> {
        val page = client.get(url, headers.newBuilder().set("Referer", referer).build()).bodyString()
        // The page of a title it doesn't have has no episode
        val episodeId = EPISODE_ID_REGEX.find(page)?.groupValues?.get(1)?.toLong() ?: return emptyList()
        // Subs and dubs share the episode, whose stream then has both audio tracks
        return resolve(episodeId).players.flatMap { player ->
            player.sources.filter { !isDub || it.hasDub }.flatMap { source ->
                // Fails on an error page, which PlaylistUtils would list as a video
                client.get(source.src, playerHeaders).close()
                playlistUtils.extractFromHls(
                    source.src,
                    masterHeaders = playerHeaders,
                    videoHeaders = playerHeaders,
                    subtitleList = player.subtitles,
                )
            }.map { it.copy(timestamps = player.timestamps, internalData = player.thumbnailsUrl.orEmpty()) }
        }
    }

    private suspend fun resolve(episodeId: Long): VidcloudResponse {
        val image = client.get("https://$GATEWAY_HOST/i/1448b", playerHeaders, CacheControl.FORCE_NETWORK).use { it.body.bytes() }
        val keys = String(image.chunk("pbCf")).parseAs<VidcloudKeysDto>()
        val challenge = Base64.decode(keys.challenge, Base64.DEFAULT)

        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val serverPoint = Base64.decode(keys.publicKey, Base64.DEFAULT).let {
            ECPoint(BigInteger(1, it.copyOfRange(1, 33)), BigInteger(1, it.copyOfRange(33, 65)))
        }
        val sharedSecret = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(serverPoint, publicKey.params)), true)
            generateSecret()
        }
        val key = SecretKeySpec(hmac(hmac(challenge, sharedSecret), KEY_INFO.toByteArray() + 1), "AES")

        val point = byteArrayOf(4) + publicKey.w.affineX.toCoordinate() + publicKey.w.affineY.toCoordinate()
        val header = ByteBuffer.allocate(20 + point.size)
            .put("VHR2".toByteArray()).put(byteArrayOf(2, 0, 0, 0))
            .putLong(keys.epoch)
            .putShort(point.size.toShort()).put(point)
            .putShort(0)
            .array()
        val origin = ORIGIN.toByteArray()
        val message = ByteBuffer.allocate(35 + origin.size + challenge.size)
            .put(1)
            .putLong(episodeId)
            .putLong(keys.time)
            .put(randomBytes(16))
            .putShort(origin.size.toShort()).put(origin)
            .put(challenge)
            .array()
        val iv = randomBytes(12)
        val body = header + iv + gcm(Cipher.ENCRYPT_MODE, key, iv, header, message)

        val answer = client.post("https://$GATEWAY_HOST/i/1448x", playerHeaders, body.toRequestBody(BINARY_MEDIA_TYPE))
            .use { it.body.bytes() }
            .chunk("vpAg")
        val masked = gcm(
            mode = Cipher.DECRYPT_MODE,
            key = key,
            iv = answer.copyOfRange(5, 17),
            aad = answer.copyOfRange(0, 5),
            data = answer.copyOfRange(17, answer.size),
        )
        return String(unmask(masked)).parseAs()
    }

    /** The data of the PNG chunk of this [type]. */
    private fun ByteArray.chunk(type: String): ByteArray {
        val buffer = ByteBuffer.wrap(this)
        var position = 8
        while (position + 12 <= size) {
            val length = buffer.getInt(position)
            val start = position + 8
            if (length < 0 || length > size - start) break
            if (String(this, position + 4, 4, Charsets.ISO_8859_1) == type) return copyOfRange(start, start + length)
            position = start + length + 4
        }
        throw Exception("Zoro's answer has changed")
    }

    /** Undoes a xorshift32 mask, seeded by the first 4 bytes. */
    private fun unmask(data: ByteArray): ByteArray {
        var state = ByteBuffer.wrap(data).int.takeIf { it != 0 } ?: 0x9E3779B9.toInt()
        return ByteArray(data.size - 4) { i ->
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            (data[i + 4].toInt() xor (state ushr 24)).toByte()
        }
    }

    private fun BigInteger.toCoordinate(): ByteArray {
        val bytes = toByteArray().takeLast(32)
        return ByteArray(32 - bytes.size) + bytes
    }

    private fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun gcm(mode: Int, key: SecretKeySpec, iv: ByteArray, aad: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, key, GCMParameterSpec(128, iv))
        updateAAD(aad)
        doFinal(data)
    }

    companion object {
        const val ORIGIN = "https://vidcloud.se"
        const val GATEWAY_HOST = "s.vidcloud.se"

        private const val KEY_INFO = "vhost/runtime/v2:POST:/i/1448x"
        private val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val EPISODE_ID_REGEX = Regex(""""episode":\{"episodeId":(\d+)""")
    }
}
