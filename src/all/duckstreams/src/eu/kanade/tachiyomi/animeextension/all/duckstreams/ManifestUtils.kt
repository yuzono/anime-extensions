package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonResource
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.ManifestDto
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

internal data class ManifestTestEntry(
    val label: String,
    val url: String,
    val name: String? = null,
    val capabilities: String? = null,
    val error: String? = null,
)

internal enum class ManifestFailureKind(val label: String) {
    MISSING("Missing manifest"),
    INVALID_URL("Invalid manifest URL"),
    HTTP_ERROR("HTTP error"),
    NETWORK_ERROR("Network error"),
    PARSE_ERROR("Manifest parse error"),
    INVALID_MANIFEST("Invalid manifest"),
    UNEXPECTED("Manifest load error"),
}

internal data class ManifestFailure(
    val kind: ManifestFailureKind,
    val summary: String,
    val cause: Throwable? = null,
    val httpStatusCode: Int? = null,
)

internal class InvalidManifestException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal fun ManifestDto.isEmptyManifest(): Boolean = types.isEmpty() && resources.isEmpty() && catalogs.isEmpty()

internal fun parseManifestJson(
    responseText: String,
    json: Json = jsonInstance,
): ManifestDto {
    if (responseText.isBlank()) {
        throw SerializationException("Empty manifest response")
    }
    val manifest = responseText.parseAs<ManifestDto>(json)
    if (manifest.isEmptyManifest()) {
        throw InvalidManifestException("Manifest declares no types, resources, or catalogs")
    }
    return manifest
}

internal fun manifestCapabilities(manifest: ManifestDto): String {
    val resources = manifest.resources.map { it.name }.toSet()
    val capabilities = buildList {
        if (AddonResource.STREAM in resources) add("streams")
        if (AddonResource.SUBTITLES in resources) add("subtitles")
        if (AddonResource.META in resources) add("meta")
        if (manifest.catalogs.isNotEmpty()) add("catalogs")
    }
    return capabilities.joinToString().ifEmpty { "no supported resources" }
}

internal fun sanitizeUrlForDiagnostics(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val normalized = if (trimmed.startsWith("stremio://", ignoreCase = true)) {
        "https://${trimmed.substring("stremio://".length)}"
    } else {
        trimmed
    }
    val parsed = normalized.toHttpUrlOrNull() ?: return "<invalid-url>"
    val scheme = if (trimmed.startsWith("stremio://", ignoreCase = true)) "stremio" else parsed.scheme
    val defaultPort = (scheme == "https" && parsed.port == 443) || (scheme == "http" && parsed.port == 80)
    val portSuffix = if (defaultPort) "" else ":${parsed.port}"
    val hasSensitiveSegments = parsed.encodedUsername.isNotEmpty() ||
        parsed.encodedPassword.isNotEmpty() ||
        parsed.encodedQuery != null ||
        parsed.encodedFragment != null ||
        (
            parsed.encodedPathSegments.any { it.isNotEmpty() } &&
                parsed.encodedPathSegments != listOf("manifest.json")
            )
    return if (!hasSensitiveSegments) {
        val cleanPath = parsed.encodedPath.ifEmpty { "/" }
        "$scheme://${parsed.host}$portSuffix$cleanPath"
    } else if (parsed.encodedPath.endsWith("/manifest.json")) {
        "$scheme://${parsed.host}$portSuffix/<redacted>/manifest.json"
    } else {
        "$scheme://${parsed.host}$portSuffix/<redacted>"
    }
}

internal fun sanitizeDiagnosticText(text: String): String {
    val singleLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
    if (singleLine.isEmpty()) return ""
    return DIAGNOSTIC_URL_REGEX.replace(singleLine) { match ->
        val raw = match.value
        val trimmed = raw.trimEnd(',', '.', ';', ')', ']', '\'', '"')
        val trailing = raw.substring(trimmed.length)
        sanitizeUrlForDiagnostics(trimmed) + trailing
    }.take(200)
}

internal fun formatManifestTestReport(entries: List<ManifestTestEntry>): String {
    if (entries.isEmpty()) return "No manifest URLs configured."
    return entries.joinToString("\n") { entry ->
        if (entry.error != null) {
            val displayUrl = entry.url.trim().takeIf(String::isNotEmpty)?.let(::sanitizeUrlForDiagnostics) ?: "(none)"
            val displayError = sanitizeDiagnosticText(entry.error).ifEmpty { "Unknown error" }
            "[FAIL] ${entry.label}: $displayUrl\n  $displayError"
        } else {
            val caps = entry.capabilities ?: "no supported resources"
            val name = entry.name?.trim()?.takeIf(String::isNotEmpty) ?: "Unnamed addon"
            "[OK] ${entry.label}: $name ($caps)"
        }
    }
}

internal fun describeManifestError(error: Throwable): String = when (error) {
    is HttpException -> "HTTP ${error.code}"
    is IOException -> error.message?.let(::sanitizeDiagnosticText)?.takeIf(String::isNotEmpty) ?: "Network error"
    is SerializationException -> error.message?.let(::sanitizeDiagnosticText)?.takeIf(String::isNotEmpty)
        ?: "Invalid manifest JSON"
    is InvalidManifestException -> error.message?.let(::sanitizeDiagnosticText)?.takeIf(String::isNotEmpty)
        ?: "Invalid manifest"
    else -> error.message?.let(::sanitizeDiagnosticText)?.takeIf(String::isNotEmpty)
        ?: error::class.simpleName
        ?: "Invalid manifest response"
}.take(200)

internal fun classifyManifestFailure(error: Throwable): ManifestFailure = when (error) {
    is HttpException -> ManifestFailure(
        kind = ManifestFailureKind.HTTP_ERROR,
        summary = "HTTP ${error.code}",
        cause = error,
        httpStatusCode = error.code,
    )
    is IOException -> ManifestFailure(
        kind = ManifestFailureKind.NETWORK_ERROR,
        summary = describeManifestError(error),
        cause = error,
    )
    is SerializationException -> ManifestFailure(
        kind = ManifestFailureKind.PARSE_ERROR,
        summary = describeManifestError(error),
        cause = error,
    )
    is InvalidManifestException -> ManifestFailure(
        kind = ManifestFailureKind.INVALID_MANIFEST,
        summary = describeManifestError(error),
        cause = error,
    )
    else -> ManifestFailure(
        kind = ManifestFailureKind.UNEXPECTED,
        summary = describeManifestError(error),
        cause = error,
    )
}

internal fun describeUnsupportedManifestResource(
    manifest: ManifestDto,
    resourceType: AddonResource,
    entryType: String,
    id: String,
    addonLabel: String = "Addon",
): String {
    val resourceName = resourceType.displayName()
    if (!manifest.supportsResourceType(resourceType, entryType)) {
        if (manifest.resources.none { it.name == resourceType }) {
            return "$addonLabel '${manifest.name}' does not provide $resourceName (provides: ${manifestCapabilities(manifest)})."
        }
        return "$addonLabel '${manifest.name}' does not provide $resourceName for '$entryType'."
    }
    val prefixes = manifest.supportedIdPrefixes(resourceType, entryType).orEmpty()
    val supportedText = if (prefixes.isEmpty()) "none" else prefixes.joinToString()
    val prefixLabel = formatIdPrefixLabel(id)
    return "$addonLabel '${manifest.name}' does not support $prefixLabel IDs for '$entryType' $resourceName (supports: $supportedText)."
}

private fun AddonResource.displayName(): String = when (this) {
    AddonResource.META -> "metadata"
    AddonResource.STREAM -> "streams"
    AddonResource.SUBTITLES -> "subtitles"
    AddonResource.UNSUPPORTED -> "resources"
}

private fun formatIdPrefixLabel(id: String): String {
    val trimmed = id.trim()
    if (trimmed.isEmpty()) return "(empty)"
    val colonIndex = trimmed.indexOf(':')
    return when {
        colonIndex > 0 -> "${trimmed.substring(0, colonIndex)}:"
        trimmed.startsWith("tt", ignoreCase = true) -> "tt"
        else -> trimmed.take(12)
    }
}

private val DIAGNOSTIC_URL_REGEX = Regex("(?i)(?:https?|stremio)://\\S+")
