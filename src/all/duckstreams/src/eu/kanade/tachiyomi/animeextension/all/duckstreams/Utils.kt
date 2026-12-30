package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.network.HttpException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.URLEncoder

/** Normalizes a Stremio manifest entry to an HTTPS manifest URL; non-manifest or unsafe URLs return null. */
internal fun normalizeManifestUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val httpsUrl = when {
        trimmed.startsWith("stremio://", ignoreCase = true) ->
            "https://${trimmed.substring("stremio://".length)}"
        trimmed.startsWith("https://", ignoreCase = true) -> trimmed
        else -> return null
    }

    val parsed = httpsUrl.toHttpUrlOrNull() ?: return null
    if (!parsed.encodedPath.endsWith("/manifest.json")) return null

    return parsed.toString()
}

/** Encodes a query/form value, keeping spaces as `+` (useful for magnet query parameters). */
fun String.urlEncode(): String = encode(this, plusForSpace = true)

/** Encodes a value for use inside a URL path segment, with spaces as `%20`. */
internal fun encodeUriValue(value: String): String = encode(value, plusForSpace = false)

private fun encode(value: String, plusForSpace: Boolean): String {
    val encoded = URLEncoder.encode(value, "UTF-8")
    return if (plusForSpace) encoded else encoded.replace("+", "%20")
}

fun String.takeNotBlank(): String? = this.takeIf { it.isNotBlank() }

/** Only IO failures and 5xx responses are worth retrying; 4xx responses fail fast. */
internal fun isTransientNetworkFailure(error: Throwable): Boolean = error is IOException ||
    (error is HttpException && error.code >= 500)
