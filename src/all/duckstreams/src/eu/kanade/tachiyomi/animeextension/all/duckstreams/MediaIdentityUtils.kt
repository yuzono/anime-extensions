package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.CatalogDto
import java.util.Locale

/**
 * Canonical media identity is always the normalized stream type (movie/series) plus the provider
 * id. Titles and aliases are discovery hints and cross-checks; they never override an id.
 */
internal data class SearchMediaCandidate(
    val title: String,
    val media: MediaUrl,
    val releaseYear: Int? = null,
)

/**
 * Validates a catalog result's declared type against its Stremio catalog type. A movie entry
 * inside a series catalog (or the reverse) is rejected instead of being silently re-labelled.
 */
internal fun reconcileCatalogMediaType(metadataType: String?, catalogType: String?): String? {
    val meta = metadataType?.let(::normalizeCatalogMediaType)
    val catalog = catalogType?.let(::normalizeCatalogMediaType)
    return when {
        meta != null && catalog != null && meta != catalog -> null
        meta != null -> meta
        catalog != null -> catalog
        else -> null
    }
}

internal fun CatalogDto.validatedMediaType(metadataType: String?): String? = reconcileCatalogMediaType(metadataType, type)

internal fun metadataIdMatches(media: MediaUrl, meta: MetaDto): Boolean {
    val requestedId = media.baseId.trim()
    val metaId = meta.id.trim()
    if (requestedId.isEmpty() || metaId.isEmpty()) return false
    return metaId.equals(requestedId, ignoreCase = true) ||
        (media.type == "movie" && normalizeImdbId(metaId) != null && normalizeImdbId(metaId) == normalizeImdbId(requestedId))
}

/** Returns null when [meta] preserves the requested canonical id and media type. */
internal fun mediaIdentityMismatch(media: MediaUrl, meta: MetaDto): String? {
    if (!metadataIdMatches(media, meta)) return "metadata id ${meta.id.ifBlank { "blank" }} does not match ${media.baseId}"

    val metaType = normalizeCatalogMediaType(meta.type)
        ?: return "metadata has no recognized media type (${meta.type.ifBlank { "blank" }})"
    if (metaType != media.type) return "metadata type $metaType does not match requested ${media.type}"
    return null
}

/** Returns verified metadata or throws a clear failure when identity cannot be established. */
internal fun verifiedMetaOrThrow(media: MediaUrl, meta: MetaDto?): MetaDto {
    val verified = meta ?: throw IllegalStateException(
        "Unable to verify metadata identity for ${media.describeIdentity()}. " +
            "Refusing to map episodes from an unverified provider entry.",
    )
    mediaIdentityMismatch(media, verified)?.let { reason ->
        throw IllegalStateException("Metadata identity validation failed for ${media.describeIdentity()}: $reason")
    }
    return verified
}

internal fun MetaDto.matchesDiscoveryTitle(title: String): Boolean {
    val query = title.trim().takeIf(String::isNotEmpty) ?: return false
    return sequenceOf(name)
        .plus(aliases.orEmpty().asSequence())
        .any { it.trim().isNotEmpty() && it.matchesExactTitle(query) }
}

internal fun MetaDto.releaseYear(): Int? = RELEASE_YEAR.find(releaseInfo.orEmpty())?.value?.toIntOrNull()

/**
 * A TVDB/IMDb series entry can be upgraded to a series-absolute anime entry only when both
 * metadata entries identify the same IMDb title and the replacement covers at least as many
 * regular episodes. This stops a single-season anime entry from truncating a multi-season show.
 */
internal fun shouldUpgradeToAbsoluteAnimeMeta(
    currentMeta: MetaDto,
    candidateMeta: MetaDto?,
    expectedImdbId: String? = currentMeta.resolvedImdbId,
): Boolean {
    val expectedImdb = normalizeImdbId(expectedImdbId) ?: return false
    val candidateImdb = normalizeImdbId(candidateMeta?.resolvedImdbId) ?: return false
    if (candidateImdb != expectedImdb) return false
    if (candidateMeta == null || !candidateMeta.hasAbsoluteAnimeIds()) return false
    return candidateMeta.regularEpisodeCount() >= currentMeta.regularEpisodeCount()
}

/** Search prefers series on an exact-title tie; an explicit host Type filter overrides that. */
internal fun mediaTypeRank(mediaType: String, preferredType: String?): Int = when {
    preferredType != null && mediaType == preferredType -> 0
    mediaType == "series" -> 1
    else -> 2
}

internal fun searchCandidateComparator(
    query: String,
    preferredType: String? = null,
): Comparator<SearchMediaCandidate> = compareBy<SearchMediaCandidate> { titleMatchRank(it.title, query) }
    .thenByDescending { titleSimilarityScore(it.title, query) }
    .thenBy { mediaTypeRank(it.media.type, preferredType) }
    .thenBy { if (ANIME_ID_PREFIX.containsMatchIn(it.media.baseId)) 0 else 1 }
    .thenByDescending { it.releaseYear ?: 0 }

internal fun rankSearchCandidates(
    candidates: List<SearchMediaCandidate>,
    query: String,
    preferredType: String? = null,
): List<SearchMediaCandidate> = candidates.sortedWith(searchCandidateComparator(query, preferredType))

/**
 * Selects a search result for playback resolution. When [requiredType] is set, a different media
 * type is never substituted; when it is null, the normal series-before-movie ranking applies.
 */
internal fun selectExactMediaCandidate(
    candidates: List<SearchMediaCandidate>,
    query: String,
    requiredType: String? = null,
    preferredType: String? = null,
): SearchMediaCandidate? {
    val normalizedQuery = query.trim().takeIf(String::isNotEmpty) ?: return null
    val exact = candidates.filter { candidate ->
        val titleMatches = candidate.title.matchesExactTitle(normalizedQuery)
        if (requiredType == null) return@filter titleMatches
        candidate.media.type == requiredType && titleMatches
    }
    return rankSearchCandidates(exact, normalizedQuery, preferredType ?: requiredType).firstOrNull()
}

/** Stable identity dedupe keeps same-title movies/series with different canonical ids. */
internal fun mediaIdentityKey(media: MediaUrl): String = listOf(
    media.type,
    media.baseId.trim().lowercase(Locale.ROOT),
    media.season?.toString().orEmpty(),
    media.episode?.toString().orEmpty(),
    media.videoId.orEmpty().lowercase(Locale.ROOT),
    media.absoluteEpisode?.toString().orEmpty(),
).joinToString("|")

internal fun catalogIdentityKey(media: MediaUrl): String = "${media.type}|${media.baseId.trim().lowercase(Locale.ROOT)}"

internal fun metaCacheKey(manifestUrl: String, metadataType: String, id: String): String = listOf(
    "meta",
    manifestUrl,
    normalizeCatalogMediaType(metadataType) ?: metadataType.lowercase(Locale.ROOT),
    metadataType.trim().lowercase(Locale.ROOT),
    id.trim().lowercase(Locale.ROOT),
).joinToString("|")

internal fun catalogCacheKey(
    manifestUrl: String,
    type: String,
    catalogId: String,
    query: String?,
    skip: Int,
): String = listOf(
    "catalog",
    manifestUrl,
    normalizeCatalogMediaType(type) ?: type.lowercase(Locale.ROOT),
    type.lowercase(Locale.ROOT),
    catalogId,
    query?.trim()?.lowercase(Locale.ROOT).orEmpty(),
    skip.coerceAtLeast(0).toString(),
).joinToString("|")

internal fun streamCacheKey(addonBaseUrl: String, media: MediaUrl): String = listOf(
    "stream",
    addonBaseUrl,
    media.type,
    media.baseId.trim().lowercase(Locale.ROOT),
    media.streamId.lowercase(Locale.ROOT),
    media.season?.toString().orEmpty(),
    media.episode?.toString().orEmpty(),
    media.absoluteEpisode?.toString().orEmpty(),
).joinToString("|")

internal fun subtitleCacheKey(
    addonBaseUrl: String,
    mediaType: String,
    requestId: String,
    extras: ReleaseSubtitleExtras?,
): String = listOf(
    "subtitle",
    addonBaseUrl,
    normalizeCatalogMediaType(mediaType) ?: mediaType.lowercase(Locale.ROOT),
    requestId.trim().lowercase(Locale.ROOT),
    extras?.cacheKey().orEmpty(),
).joinToString("|")

internal fun MediaUrl.describeIdentity(): String = buildString {
    append(type)
    append(' ')
    append(mediaLabel())
    when {
        absoluteEpisode != null -> append(" abs=$absoluteEpisode")
        season != null && episode != null -> append(" S$season" + "E$episode")
    }
    videoId?.takeIf(String::isNotBlank)?.let { append(" v=$it") }
}

internal fun ExpectedEpisode.describe(): String = buildString {
    append("season=${season ?: "-"}")
    append(" episode=${episode ?: "-"}")
    append(" absolute=${absolute ?: "-"}")
}

private fun MediaUrl.mediaLabel(): String = "$baseId"

private val RELEASE_YEAR = Regex("(?<!\\d)(19\\d{2}|20\\d{2})(?!\\d)")
