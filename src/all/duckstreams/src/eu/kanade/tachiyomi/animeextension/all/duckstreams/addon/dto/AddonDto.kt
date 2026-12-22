package eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
data class AddonDto(
    val transportUrl: String,
    val manifest: ManifestDto,
) {
    fun getTransportUrl(): HttpUrl {
        val url = transportUrl.toHttpUrl()

        return url.newBuilder()
            .fragment(null)
            .removePathSegment(url.pathSize - 1)
            .build()
    }
}

@Serializable
data class ManifestDto(
    val name: String = "Addon",
    val types: List<String> = emptyList(),

    @Serializable(with = ResourceListSerializer::class)
    val resources: List<ResourceDto> = emptyList(),
    val catalogs: List<CatalogDto> = emptyList(),
    val idPrefixes: List<String>? = null,
) {
    /** Effective id prefixes for [resource], letting explicit resource prefixes override root prefixes. */
    fun effectiveIdPrefixes(resource: ResourceDto): List<String>? = resource.idPrefixes ?: idPrefixes

    fun supportsResourceType(resourceType: AddonResource, entryType: String): Boolean {
        if (types.none { it.equals(entryType, ignoreCase = true) }) return false
        return resources.any { resource ->
            resource.name == resourceType &&
                resource.types?.any { it.equals(entryType, ignoreCase = true) } != false
        }
    }

    fun supportedIdPrefixes(resourceType: AddonResource, entryType: String): List<String>? {
        if (!supportsResourceType(resourceType, entryType)) return null
        val matchingResources = resources.filter { resource ->
            resource.name == resourceType &&
                resource.types?.any { it.equals(entryType, ignoreCase = true) } != false
        }
        val resolvedPrefixes = matchingResources.map(::effectiveIdPrefixes)
        // Any unrestricted matching resource means the addon accepts any id prefix for this type.
        if (resolvedPrefixes.any { it == null }) return null
        return resolvedPrefixes.filterNotNull().flatten().distinct()
    }

    fun isValidResource(resourceType: AddonResource, entryType: String, id: String): Boolean = resources.any { resource ->
        resource.name == resourceType &&
            resource.types?.any { it.equals(entryType, ignoreCase = true) } != false &&
            effectiveIdPrefixes(resource)?.any { prefix -> id.startsWith(prefix, ignoreCase = true) } != false
    }

    fun supports(resourceType: AddonResource, entryType: String, id: String): Boolean = supportsResourceType(resourceType, entryType) && isValidResource(resourceType, entryType, id)
}
