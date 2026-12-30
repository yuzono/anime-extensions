package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.CatalogDto
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Locale

private const val FILTER_TYPE = "Type"
private const val FILTER_GENRE = "Genre"
private const val FILTER_YEAR = "Year"
private const val FILTER_CATALOG = "Catalog"

internal class CatalogTypeFilter : AnimeFilter.Select<String>(FILTER_TYPE, arrayOf("Any", "Series", "Movie"))
internal class CatalogGenreFilter : AnimeFilter.Text(FILTER_GENRE)
internal class CatalogYearFilter : AnimeFilter.Text(FILTER_YEAR)
internal class CatalogNameFilter : AnimeFilter.Text(FILTER_CATALOG)

internal fun catalogFilterList(): AnimeFilterList = AnimeFilterList(
    CatalogTypeFilter(),
    CatalogGenreFilter(),
    CatalogYearFilter(),
    CatalogNameFilter(),
)

/** Filter state parsed from the host screen, independent of the source instance. */
internal data class CatalogFilters(
    val type: String? = null,
    val genres: List<String> = emptyList(),
    val yearRange: IntRange? = null,
    val catalogQuery: String? = null,
) {
    fun matchesCatalog(catalog: CatalogDto): Boolean {
        if (type != null && normalizeCatalogMediaType(catalog.type) != type) return false
        val query = catalogQuery ?: return true
        return catalog.id.contains(query, ignoreCase = true) ||
            catalog.name.orEmpty().contains(query, ignoreCase = true)
    }

    fun matchesMeta(meta: MetaDto, catalog: CatalogDto): Boolean {
        if (type != null) {
            val metaType = normalizeCatalogMediaType(meta.type.ifBlank { catalog.type })
                ?: normalizeCatalogMediaType(catalog.type)
            if (metaType != type) return false
        }
        if (genres.isNotEmpty()) {
            val metaGenres = meta.genres.orEmpty().map { it.lowercase(Locale.ROOT) }
            if (genres.none { genre -> metaGenres.any { it.contains(genre) } }) return false
        }
        val range = yearRange ?: return true
        val year = YEAR_REGEX.find(meta.releaseInfo.orEmpty())?.value?.toIntOrNull() ?: return true
        return year in range
    }
}

internal fun parseCatalogFilters(filters: AnimeFilterList): CatalogFilters {
    var type: String? = null
    var genres = emptyList<String>()
    var yearRange: IntRange? = null
    var catalogQuery: String? = null

    for (filter in filters) {
        when {
            filter.name == FILTER_TYPE && filter is AnimeFilter.Select<*> -> {
                type = when (filter.state) {
                    1 -> "series"
                    2 -> "movie"
                    else -> null
                }
            }
            filter.name == FILTER_GENRE -> {
                genres = filter.state.toString()
                    .split(',', ';')
                    .map { it.trim().lowercase(Locale.ROOT) }
                    .filter(String::isNotEmpty)
                    .distinct()
            }
            filter.name == FILTER_YEAR -> {
                yearRange = parseYearRange(filter.state.toString())
            }
            filter.name == FILTER_CATALOG -> {
                catalogQuery = filter.state.toString().trim().takeIf(String::isNotEmpty)
            }
        }
    }

    return CatalogFilters(type, genres, yearRange, catalogQuery)
}

internal fun parseYearRange(raw: String): IntRange? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    val single = SINGLE_YEAR.matchEntire(value)
    if (single != null) {
        val year = single.groupValues[1].toInt()
        return year..year
    }
    val range = RANGE_YEAR.matchEntire(value) ?: return null
    val start = range.groupValues[1].toInt()
    val end = range.groupValues[2].takeIf(String::isNotEmpty)?.toInt() ?: 9999
    return if (start <= end) start..end else end..start
}

private val YEAR_REGEX = Regex("(?<!\\d)(19\\d{2}|20\\d{2})(?!\\d)")
private val SINGLE_YEAR = Regex("^(\\d{4})$")
private val RANGE_YEAR = Regex("^(\\d{4})\\s*(?:[-~]|to)?\\s*(\\d{4})?$")
