package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import android.util.Base64
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonBody
import keiyoushi.utils.toJsonRequestBody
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

    suspend fun embedsFromUrl(url: String): List<String> {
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

        val embeds = mutableListOf<String>()
        for (quality in QUALITY_ORDER + sources.qualities.keys.filterNot { it in QUALITY_ORDER }) {
            val servers = sources.qualities[quality]?.servers.orEmpty()
            for (server in servers) {
                val embed = resolve(api, ajaxHeaders, session, server.token) ?: continue
                embeds += embed
            }
        }
        return embeds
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
        private val QUALITY_ORDER = listOf("4k", "fhd", "hd", "sd")
        private const val IV_SIZE = 12
        private const val TAG_SIZE = 16
    }
}
