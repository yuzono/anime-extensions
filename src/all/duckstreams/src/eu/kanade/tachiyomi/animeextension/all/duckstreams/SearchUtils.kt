package eu.kanade.tachiyomi.animeextension.all.duckstreams

import okhttp3.HttpUrl
import java.util.Locale

internal fun catalogRequestUrl(
    baseUrl: HttpUrl,
    type: String,
    catalogId: String,
    query: String?,
    skip: Int = 0,
): HttpUrl {
    val builder = baseUrl.newBuilder()
        .addPathSegment("catalog")
        .addPathSegment(type)

    if (query.isNullOrBlank()) {
        if (skip > 0) {
            builder.addPathSegment(catalogId)
                .addPathSegment("skip=$skip.json")
        } else {
            builder.addPathSegment("$catalogId.json")
        }
    } else {
        val extras = buildString {
            append("search=")
            append(encodeUriValue(query.trim()))
            if (skip > 0) {
                append("&skip=")
                append(skip)
            }
        }
        builder.addPathSegment(catalogId)
            .addEncodedPathSegment("$extras.json")
    }

    return builder.build()
}

internal fun String.isMediaType(): Boolean = normalizeCatalogMediaType(this) != null || equals("anime", ignoreCase = true)

internal fun String.normalizedTitle(): String = lowercase(Locale.ROOT)
    .split(TITLE_SEPARATOR)
    .filter(String::isNotBlank)
    .joinToString(" ")

internal fun String.compactTitle(): String = lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

internal fun String.matchesExactTitle(other: String): Boolean {
    val normalized = normalizedTitle()
    val otherNormalized = other.normalizedTitle()
    if (normalized.isEmpty() || otherNormalized.isEmpty()) return false
    return normalized == otherNormalized || compactTitle() == other.compactTitle()
}

internal fun String.matchesTitleQuery(query: String): Boolean {
    val normalized = normalizedTitle()
    val normalizedQuery = query.normalizedTitle()
    val titleTokens = normalized.titleTokens()
    val queryTokens = normalizedQuery.titleTokens()
    if (titleTokens.isEmpty() || queryTokens.isEmpty()) return false

    // Keep leading articles meaningful in multiword queries, so "The Boys" does not match "Boys State".
    if (normalizedQuery.split(' ').any { it in TITLE_STOP_WORDS } && !normalized.contains(normalizedQuery)) {
        return false
    }
    val compactQuery = query.compactTitle()
    if (compactQuery.length >= 3 && compactTitle().contains(compactQuery)) return true
    return queryTokens.all { it in titleTokens }
}

internal fun titleMatchRank(title: String, query: String): Int {
    val titleNormalized = title.normalizedTitle()
    val queryNormalized = query.normalizedTitle()
    val titleCompact = title.compactTitle()
    val queryCompact = query.compactTitle()
    return when {
        queryNormalized.isEmpty() || queryCompact.isEmpty() -> 3
        titleNormalized == queryNormalized || titleCompact == queryCompact -> 0
        titleNormalized.startsWith("$queryNormalized ") || titleCompact.startsWith(queryCompact) -> 1
        titleNormalized.contains(" $queryNormalized ") ||
            (queryCompact.length >= 3 && titleCompact.contains(queryCompact)) -> 2
        else -> 3
    }
}

internal fun titleSimilarityScore(title: String, query: String): Int {
    val titleTokens = title.normalizedTitle().titleTokens()
    val queryTokens = query.normalizedTitle().titleTokens()
    val overlap = queryTokens.count { it in titleTokens }
    val extraTokens = (titleTokens.size - overlap).coerceAtLeast(0)
    val titleCompact = title.compactTitle()
    val queryCompact = query.compactTitle()
    var score = overlap * 10 - extraTokens

    if (queryCompact.isNotEmpty()) {
        score += when {
            titleCompact == queryCompact -> 100
            titleCompact.startsWith(queryCompact) -> 30
            queryCompact.length >= 3 && titleCompact.contains(queryCompact) -> 15
            else -> 0
        }
        score += titleCompact.commonPrefixWith(queryCompact).length
    }
    return score
}

internal fun preferredFallbackFlags(language: String, languageMatches: List<Boolean>): List<Boolean> {
    if (language.isBlank() || languageMatches.isEmpty() || languageMatches.any { it }) {
        return languageMatches
    }

    // If the requested language is absent, keep the best available stream as the preferred fallback.
    return languageMatches.indices.map { it == 0 }
}

private fun String.titleTokens(): Set<String> = split(' ')
    .filter { it.isNotBlank() && it !in TITLE_STOP_WORDS }
    .toSet()

private val TITLE_SEPARATOR = Regex("""[^\p{L}\p{N}]+""")

private val TITLE_STOP_WORDS = setOf(
    "the", "a", "an", "of", "and", "or", "to", "in", "on", "at", "for", "with",
)
