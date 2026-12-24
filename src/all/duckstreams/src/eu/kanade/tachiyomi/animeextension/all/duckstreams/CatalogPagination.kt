package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.CatalogDto
import java.util.IdentityHashMap

internal data class CatalogChunk<T>(
    val entries: List<T>,
    val rawKeys: List<String>,
    val rawCount: Int,
    val hasMore: Boolean,
)

internal data class PagedCatalogEntries<T>(
    val entries: List<T>,
    val hasMore: Boolean,
)

/**
 * Interleaves catalogs by local item index (A0, B0, C0, A1, B1, ...). Extending a catalog with
 * later pages only appends items at the end, so the combined prefix stays stable across host
 * page requests instead of shifting entries from later catalogs into skipped positions.
 */
internal fun <T> interleaveCatalogEntries(catalogs: List<List<T>>): List<T> {
    val longest = catalogs.maxOfOrNull { it.size } ?: 0
    return buildList {
        for (index in 0 until longest) {
            for (entries in catalogs) {
                entries.getOrNull(index)?.let(::add)
            }
        }
    }
}

private data class CatalogState<T>(
    val catalog: CatalogDto,
    val entries: MutableList<T> = mutableListOf(),
    val seenRawKeys: MutableSet<String> = mutableSetOf(),
    var nextSkip: Int = 0,
    var exhausted: Boolean = false,
)

/**
 * Builds each host page from all selected catalogs using per-catalog `skip` cursors. A round
 * fetches the next chunk of every non-exhausted catalog in parallel; rounds continue only while
 * the processed, deduplicated pool has fewer entries than the requested page end (unless all
 * catalogs are exhausted or the safety round cap is reached).
 */
internal suspend fun <T> paginateCatalogs(
    catalogs: List<CatalogDto>,
    page: Int,
    pageSize: Int,
    process: (List<T>) -> List<T>,
    fetchChunk: suspend (CatalogDto, Int) -> CatalogChunk<T>,
    keySelector: (T) -> Any? = { it },
): PagedCatalogEntries<T> {
    if (catalogs.isEmpty()) return PagedCatalogEntries(emptyList(), false)

    val safePage = page.coerceAtLeast(1)
    val offset = (safePage - 1) * pageSize
    val target = offset + pageSize
    val states = catalogs.map { catalog -> CatalogState<T>(catalog) }
    val accumulated = mutableListOf<T>()
    val seenProcessedKeys = mutableSetOf<Any?>()
    var rounds = 0

    while (true) {
        val anyActive = states.any { !it.exhausted }
        if (accumulated.size >= target || !anyActive || rounds >= MAX_CATALOG_ROUNDS) break

        val active = states.filter { !it.exhausted }
        val chunks = active.mapBounded(MAX_CONCURRENT_CATALOG_FETCHES) { state ->
            state to fetchChunk(state.catalog, state.nextSkip)
        }
        val roundEntriesByState = IdentityHashMap<CatalogState<T>, List<T>>(chunks.size)
        for ((state, chunk) in chunks) {
            val wasFirstChunk = state.nextSkip == 0
            state.nextSkip += chunk.rawCount
            val newKeys = chunk.rawKeys.filter { state.seenRawKeys.add(it) }
            state.entries += chunk.entries
            if (chunk.rawCount <= 0 || !chunk.hasMore || (!wasFirstChunk && newKeys.isEmpty())) {
                state.exhausted = true
            }
            roundEntriesByState[state] = chunk.entries
        }
        // Interleave and process only the newly fetched round, then append unseen entries so
        // earlier page positions never shift when later chunks pass filtering.
        val roundInterleaved = interleaveCatalogEntries(states.map { roundEntriesByState[it].orEmpty() })
        for (entry in process(roundInterleaved)) {
            if (seenProcessedKeys.add(keySelector(entry))) {
                accumulated += entry
            }
        }
        rounds++
    }

    val pageEntries = accumulated.drop(offset).take(pageSize)
    val hasMore = accumulated.size > offset + pageEntries.size ||
        (accumulated.size >= target && states.any { !it.exhausted })
    return PagedCatalogEntries(pageEntries, hasMore)
}

private const val MAX_CATALOG_ROUNDS = 20
private const val MAX_CONCURRENT_CATALOG_FETCHES = 4
