package eu.kanade.tachiyomi.multisrc.jellyfin

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonNamingStrategy
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

/** Maps the camelCase properties of the DTOs to the PascalCase keys of the Jellyfin API. */
@OptIn(ExperimentalSerializationApi::class)
object PascalCaseToCamelCase : JsonNamingStrategy {
    override fun serialNameForJson(descriptor: SerialDescriptor, elementIndex: Int, serialName: String): String = serialName.replaceFirstChar { it.uppercase() }
}

class DeviceInfo(
    val clientName: String,
    val version: String,
    val id: String,
    val name: String,
)

/** Builds the value of the `Authorization` header Jellyfin expects, with the [token] once logged in. */
fun buildAuthHeader(deviceInfo: DeviceInfo, token: String? = null): String {
    val params = listOf(
        "Client" to deviceInfo.clientName,
        "Version" to deviceInfo.version,
        "DeviceId" to deviceInfo.id,
        "Device" to deviceInfo.name,
        "Token" to token,
    )
    return params.filter { it.second != null }.joinToString(prefix = "MediaBrowser ") { (key, value) ->
        val encoded = URLEncoder.encode(value!!.trim().replace("\n", " "), "UTF-8").replace("+", "%20")
        "$key=\"$encoded\""
    }
}

fun String.getImageUrl(baseUrl: String, id: String): String = baseUrl.toHttpUrl().newBuilder()
    .addPathSegment("Items")
    .addPathSegment(id)
    .addPathSegment("Images")
    .addPathSegment("Primary")
    .addQueryParameter("tag", this)
    .build()
    .toString()

fun String.getBackdropImageUrl(baseUrl: String, id: String): String = baseUrl.toHttpUrl().newBuilder()
    .addPathSegment("Items")
    .addPathSegment(id)
    .addPathSegment("Images")
    .addPathSegment("Backdrop")
    .addPathSegment("0")
    .addQueryParameter("tag", this)
    .build()
    .toString()
