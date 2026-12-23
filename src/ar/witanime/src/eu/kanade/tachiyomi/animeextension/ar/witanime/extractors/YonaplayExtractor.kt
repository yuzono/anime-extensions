package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonBody
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Yonaplay is a server picker: its embed page lists hosters behind a signed JSON API. */
class YonaplayExtractor(private val client: OkHttpClient, private val headers: Headers) {

    /**
     * Returns the videos of the first server that [videosFromEmbed] finds any for, starting with the best
     * quality up to [resolution]. A server that fails is skipped.
     */
    suspend fun videosFromUrl(url: String, resolution: Int?, videosFromEmbed: suspend (String) -> List<Video>): List<Video> {
        val embedUrl = url.toHttpUrl()
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val api = "$origin/api"
        val pageHeaders = headers.newBuilder()
            .set("Referer", url)
            .build()
        client.get(url, pageHeaders).close()

        val ajaxHeaders = pageHeaders.newBuilder()
            .set("Accept", "application/json")
            .set("Origin", origin)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()

        val session = client.post("$api/init-session.php", ajaxHeaders, "{}".toJsonBody())
            .parseAs<SessionDto>()
        if (!session.success || session.code.isEmpty() || session.key.isEmpty()) return emptyList()

        val sources = client.post("$api/sources.php", ajaxHeaders, CodeRequest(session.code).toJsonRequestBody())
            .parseAs<SourcesDto>()
        if (!sources.success) return emptyList()

        for (server in sources.qualities.bestFirst(resolution ?: Int.MAX_VALUE).flatMap { it.servers }) {
            try {
                val embed = resolve(api, ajaxHeaders, session, server.token) ?: continue
                videosFromEmbed(embed).ifEmpty { null }?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try the next server
            }
        }
        return emptyList()
    }

    /** The qualities up to [limit] from high to low, then the ones above it from low to high, then unknown ones. */
    private fun Map<String, QualityDto>.bestFirst(limit: Int): List<QualityDto> {
        val (known, unknown) = entries.partition { it.key.lowercase() in QUALITY_RESOLUTION }
        val (within, above) = known.map { QUALITY_RESOLUTION.getValue(it.key.lowercase()) to it.value }.partition { it.first <= limit }
        return within.sortedByDescending { it.first }.map { it.second } +
            above.sortedBy { it.first }.map { it.second } +
            unknown.map { it.value }
    }

    private suspend fun resolve(
        api: String,
        ajaxHeaders: Headers,
        session: SessionDto,
        token: String,
    ): String? {
        if (token.isEmpty()) return null
        val resolved = client.post(
            "$api/api.php",
            ajaxHeaders,
            ResolveRequest(session.code, token, session.key).toJsonRequestBody(),
        ).parseAs<ResolveDto>()
        val payload = resolved.data?.takeIf { resolved.success && it.isNotEmpty() } ?: return null
        return decrypt(payload, session.key)?.takeIf { it.startsWith("http") }
    }

    private fun decrypt(payload: String, pageKey: String): String? = runCatching {
        val raw = Base64.decode(payload, Base64.DEFAULT)
        if (raw.size <= IV_SIZE + TAG_SIZE) return null
        val iv = raw.copyOfRange(0, IV_SIZE)
        val tag = raw.copyOfRange(IV_SIZE, IV_SIZE + TAG_SIZE)
        val cipherText = raw.copyOfRange(IV_SIZE + TAG_SIZE, raw.size)
        val key = MessageDigest.getInstance("SHA-256").digest(pageKey.toByteArray())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, iv))
        cipher.doFinal(cipherText + tag).toString(Charsets.UTF_8)
    }.getOrNull()

    @Serializable
    private class SessionDto(
        val success: Boolean = false,
        @SerialName("c") val code: String = "",
        @SerialName("k") val key: String = "",
    )

    @Serializable
    private class CodeRequest(val code: String)

    @Serializable
    private class ResolveRequest(
        val code: String,
        val token: String,
        val key: String,
    )

    @Serializable
    private class SourcesDto(
        val success: Boolean = false,
        val qualities: Map<String, QualityDto> = emptyMap(),
    )

    @Serializable
    private class QualityDto(
        val servers: List<ServerDto> = emptyList(),
    )

    @Serializable
    private class ServerDto(
        val token: String = "",
    )

    @Serializable
    private class ResolveDto(
        val success: Boolean = false,
        @SerialName("d") val data: String? = null,
    )

    companion object {
        private val QUALITY_RESOLUTION = mapOf("4k" to 2160, "fhd" to 1080, "hd" to 720, "sd" to 480)
        private const val IV_SIZE = 12
        private const val TAG_SIZE = 16
    }
}
