package eu.kanade.tachiyomi.animeextension.all.duckstreams

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.text.InputType
import android.util.Log
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.AddonManager
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.AddonRole
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonResource
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.CatalogDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.ExtraType
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.ManifestDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.parseStreamAddonSlotSpecs
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeSeasonUpdate
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

internal data class CanonicalMetaResult(
    val meta: MetaDto? = null,
    val failure: Exception? = null,
    val mismatchReason: String? = null,
)

internal data class ResolvedMediaIdentity(
    val media: MediaUrl,
    val meta: MetaDto,
    val updatedUrl: String? = null,
    val resolutionSource: String,
)

internal fun preservesCanonicalIdentity(original: MediaUrl, candidate: MediaUrl): Boolean {
    if (candidate.type != original.type) return false
    val originalBase = original.baseId.trim()
    val candidateBase = candidate.baseId.trim()
    if (originalBase.isEmpty() || candidateBase.isEmpty()) return false
    if (!candidateBase.equals(originalBase, ignoreCase = true)) return false
    if (original.season != null && candidate.season != null && original.season != candidate.season) return false
    if (original.episode != null && candidate.episode != null && original.episode != candidate.episode) return false
    if (original.videoId != null && candidate.videoId != null &&
        !original.videoId.equals(candidate.videoId, ignoreCase = true)
    ) {
        return false
    }
    if (original.absoluteEpisode != null && candidate.absoluteEpisode != null &&
        original.absoluteEpisode != candidate.absoluteEpisode
    ) {
        return false
    }
    return true
}

/**
 * Resolves a catalog/library entry to its canonical [MediaUrl] and verified [MetaDto].
 *
 * When [rawUrl] already parses into a canonical [MediaUrl], its provider, base id, media type,
 * metadata type, episode coordinates, video id, and explicit absolute number remain authoritative:
 * a temporary metadata lookup failure never falls back to a different base id or provider via
 * title search. Search fallback is permitted only when [rawUrl] has no canonical identity, or
 * when a search candidate matches the original canonical identity while preserving all canonical
 * fields of [rawUrl].
 */
internal suspend fun resolveMediaIdentity(
    rawUrl: String,
    title: String,
    fetchCanonicalMeta: suspend (MediaUrl) -> CanonicalMetaResult,
    searchCandidatesByTitle: suspend (String) -> List<SearchMediaCandidate>,
    onDiagnostic: (source: String, requested: MediaUrl?, resolved: MediaUrl, meta: MetaDto) -> Unit = { _, _, _, _ -> },
): ResolvedMediaIdentity? {
    val current = parseMediaUrl(rawUrl)
    if (current != null) {
        val direct = fetchCanonicalMeta(current)
        val directMeta = direct.meta
        if (directMeta != null && mediaIdentityMismatch(current, directMeta) == null) {
            val source = if (directMeta.matchesDiscoveryTitle(title) || title.isBlank() || directMeta.name.isBlank()) {
                "canonical-id"
            } else {
                // IDs are primary; a localized title difference is only a diagnostic warning.
                "canonical-id-title-differs"
            }
            onDiagnostic(source, current, current, directMeta)
            return ResolvedMediaIdentity(
                media = current,
                meta = directMeta,
                resolutionSource = source,
            )
        }
        if (directMeta != null && !metadataIdMatches(current, directMeta)) {
            onDiagnostic("metadata-id-mismatch", current, current, directMeta)
        }

        // Preserve canonical identity across temporary metadata failures; only consult title
        // search when no fetch exception occurred, and never switch to a different base id.
        val query = title.trim()
        if (direct.failure == null && query.isNotBlank()) {
            val candidates = try {
                searchCandidatesByTitle(query)
                    .filter { preservesCanonicalIdentity(current, it.media) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            for (candidate in rankSearchCandidates(candidates, query, preferredType = current.type)) {
                val fallbackLookup = fetchCanonicalMeta(candidate.media)
                val fallbackMeta = fallbackLookup.meta ?: continue
                if (mediaIdentityMismatch(candidate.media, fallbackMeta) != null) continue
                if (!preservesCanonicalIdentity(current, candidate.media)) continue
                onDiagnostic("canonical-id-search-fallback", current, current, fallbackMeta)
                return ResolvedMediaIdentity(
                    media = current,
                    meta = fallbackMeta,
                    resolutionSource = "canonical-id-search-fallback",
                )
            }
        }

        throw buildCanonicalResolutionFailure(current, direct)
    }

    val query = title.trim()
    if (query.isBlank()) return null

    val searchCandidates = searchCandidatesByTitle(query)
    val exactMatch = selectExactMediaCandidate(
        candidates = searchCandidates,
        query = query,
        requiredType = null,
    ) ?: return null
    val selected = fetchCanonicalMeta(exactMatch.media)
    if (selected.failure != null) {
        throw buildCanonicalResolutionFailure(exactMatch.media, selected)
    }
    val selectedMeta = selected.meta ?: return null
    if (mediaIdentityMismatch(exactMatch.media, selectedMeta) != null) return null
    onDiagnostic("exact-title-search", null, exactMatch.media, selectedMeta)
    return ResolvedMediaIdentity(
        media = exactMatch.media,
        meta = selectedMeta,
        updatedUrl = mediaUrl(exactMatch.media),
        resolutionSource = "exact-title-search",
    )
}

private fun buildCanonicalResolutionFailure(
    media: MediaUrl,
    lookup: CanonicalMetaResult,
): IllegalStateException {
    lookup.failure?.let { cause ->
        val rawReason = cause.message?.takeIf(String::isNotBlank) ?: cause::class.simpleName ?: "unknown error"
        val reason = sanitizeDiagnosticText(rawReason).ifEmpty { cause::class.simpleName ?: "unknown error" }
        return IllegalStateException(
            "Metadata lookup failed for ${media.describeIdentity()}: $reason",
            cause,
        )
    }
    lookup.mismatchReason?.let { reason ->
        return IllegalStateException(
            "Metadata identity validation failed for ${media.describeIdentity()}: $reason",
        )
    }
    return IllegalStateException(
        "Unable to verify metadata identity for ${media.describeIdentity()}. " +
            "Refusing to substitute another series or season.",
    )
}

internal fun parseStreamResponse(
    responseText: String,
    media: MediaUrl,
    json: Json = jsonInstance,
): List<StreamDto> = try {
    responseText.parseAs<StreamResultDto>(json).streams
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    val reason = e.message ?: e::class.simpleName ?: "unknown error"
    throw IllegalStateException(
        "AIOStreams stream response parse failed for ${media.type}/${media.streamId}: $reason",
        e,
    )
}

@Suppress("unused")
@keiyoushi.annotation.Source
abstract class DuckStreams :
    AniSource(),
    ConfigurableAnimeSource {
    override val supportsLatest = true

    override fun getAnimeUrl(anime: SAnime): String {
        val baseId = parseMediaUrl(anime.url)?.baseId
        return if (baseId != null && baseId.startsWith("tt")) {
            "https://www.imdb.com/title/$baseId/"
        } else {
            baseUrl
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // Be polite to addons and metadata providers: bursts of catalog/subtitle requests are
        // capped and smoothed instead of hammering the same hosts concurrently.
        .rateLimit(permits = 30, period = 1.seconds)

    private val preferences by getPreferencesLazy()

    // ============================== Search ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = try {
        fetchCatalogListing(
            page = page,
            query = null,
            searchableOnly = false,
            filters = CatalogFilters(),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AnimesPage(emptyList(), false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = try {
        // Expose Latest using catalogs that advertise `lastVideos` (recently updated entries),
        // falling back to all catalogs when a metadata addon does not publish that hint.
        fetchCatalogListing(
            page = page,
            query = null,
            searchableOnly = false,
            filters = CatalogFilters(),
            preferRecentCatalogs = true,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AnimesPage(emptyList(), false)
    }

    override fun getFilterList(): AnimeFilterList = catalogFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val parsedFilters = try {
            parseCatalogFilters(filters)
        } catch (_: Exception) {
            CatalogFilters()
        }

        return try {
            fetchCatalogListing(
                page = page,
                query = query.trim().takeIf(String::isNotEmpty),
                searchableOnly = query.isNotBlank(),
                filters = parsedFilters,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AnimesPage(emptyList(), false)
        }
    }

    private fun selectCatalogs(
        manifest: ManifestDto,
        searchableOnly: Boolean,
        filters: CatalogFilters,
        preferRecentCatalogs: Boolean,
    ): List<CatalogDto> {
        val mediaCatalogs = manifest.catalogs
            .filter { catalog ->
                catalog.type.isMediaType() &&
                    (
                        if (searchableOnly) {
                            catalog.extra.orEmpty().any { extra -> extra.type == ExtraType.SEARCH }
                        } else {
                            !catalog.hasRequiredExtras()
                        }
                        ) &&
                    filters.matchesCatalog(catalog)
            }
            .distinctBy { "${it.type.lowercase(Locale.ROOT)}:${it.id}" }
        if (!preferRecentCatalogs) return mediaCatalogs
        val recent = mediaCatalogs.filter { !it.lastVideos.isNullOrEmpty() }
        return recent.ifEmpty { mediaCatalogs }
    }

    private suspend fun fetchCatalogListing(
        page: Int,
        query: String?,
        searchableOnly: Boolean,
        filters: CatalogFilters,
        preferRecentCatalogs: Boolean = false,
    ): AnimesPage {
        val manifestUrl = metadataManifestUrl()
        val resolved = getManifest(manifestUrl) ?: return AnimesPage(emptyList(), false)
        val catalogs = selectCatalogs(resolved.manifest, searchableOnly, filters, preferRecentCatalogs)
        if (catalogs.isEmpty()) return AnimesPage(emptyList(), false)

        val paged = paginateCatalogs(
            catalogs = catalogs,
            page = page,
            pageSize = PAGE_SIZE,
            process = { rawEntries ->
                processCatalogEntries(rawEntries, query, filters.type)
            },
            fetchChunk = { catalog, skip ->
                fetchCatalogPage(resolved.manifest, resolved.baseUrl, catalog, query, skip, filters)
            },
            keySelector = { parseMediaUrl(it.url)?.let(::catalogIdentityKey) ?: it.url },
        )
        return AnimesPage(paged.entries, paged.hasMore)
    }

    private suspend fun getPopularEntries(): List<SAnime> {
        val manifestUrl = metadataManifestUrl()
        val resolved = getManifest(manifestUrl) ?: return emptyList()
        val catalogs = selectCatalogs(resolved.manifest, searchableOnly = false, filters = CatalogFilters(), preferRecentCatalogs = false)
        return catalogs.mapBounded(MAX_CONCURRENT_CATALOGS) { catalog ->
            fetchCatalogPage(resolved.manifest, resolved.baseUrl, catalog, query = null, skip = 0, filters = CatalogFilters()).entries
        }.flatten().distinctByIdentity()
    }

    private suspend fun getSearchEntries(query: String): List<SAnime> {
        val manifestUrl = metadataManifestUrl()
        val resolved = getManifest(manifestUrl) ?: return emptyList()
        val catalogs = selectCatalogs(resolved.manifest, searchableOnly = true, filters = CatalogFilters(), preferRecentCatalogs = false)
        val rawResults = catalogs.mapBounded(MAX_CONCURRENT_CATALOGS) { catalog ->
            fetchCatalogPage(resolved.manifest, resolved.baseUrl, catalog, query, skip = 0, filters = CatalogFilters()).entries
        }.flatten()
        return processCatalogEntries(rawResults, query, preferredType = null)
    }

    private fun SAnime.matchesQuery(query: String): Boolean = title.matchesTitleQuery(query)

    /**
     * Shared by search screens and title-resolution fallbacks so both paths rank and deduplicate
     * media identically: strict title matches first, then fuzzy/provider matches, series before
     * movie on exact-title ties, anime ids before generic ids, and canonical id dedupe.
     */
    private fun processCatalogEntries(
        entries: List<SAnime>,
        query: String?,
        preferredType: String?,
    ): List<SAnime> {
        if (query.isNullOrBlank()) return entries.distinctByIdentity()
        // Some addons advertise a search extra but ignore the query and return their popular list.
        val strictResults = entries.filter { it.matchesQuery(query) }
        // Providers resolve romaji/synonym queries to localized titles
        // ("Boku no Hero Academia" -> "My Hero Academia"). Prefer strict matches, but keep
        // ranked provider results when none match word-for-word.
        val chosen = strictResults.ifEmpty { entries }
        return rankByQuery(chosen, query, preferredType).distinctByIdentity()
    }

    private fun List<SAnime>.distinctByIdentity(): List<SAnime> = distinctBy { anime ->
        parseMediaUrl(anime.url)?.let(::catalogIdentityKey) ?: anime.url
    }

    private fun rankByQuery(animes: List<SAnime>, query: String, preferredType: String? = null): List<SAnime> {
        val comparator = searchCandidateComparator(query, preferredType)
        return animes.map { anime ->
            anime to parseMediaUrl(anime.url)?.let { SearchMediaCandidate(anime.title, it) }
        }.sortedWith { left, right ->
            when {
                left.second == null && right.second == null -> 0
                left.second == null -> 1
                right.second == null -> -1
                else -> comparator.compare(left.second, right.second)
            }
        }.map { it.first }
    }

    private suspend fun fetchCatalogPage(
        manifest: ManifestDto,
        base: HttpUrl,
        catalog: CatalogDto,
        query: String?,
        skip: Int,
        filters: CatalogFilters,
    ): CatalogChunk<SAnime> {
        if (!filters.matchesCatalog(catalog)) return CatalogChunk(emptyList(), emptyList(), 0, false)
        if (manifest.types.none { it.equals(catalog.type, ignoreCase = true) }) {
            return CatalogChunk(emptyList(), emptyList(), 0, false)
        }

        val url = catalogRequestUrl(base, catalog.type, catalog.id, query, skip)
        return try {
            val cacheKey = catalogCacheKey(base.toString(), catalog.type, catalog.id, query, skip)
            val dto = getCatalogResult(url, cacheKey)
            val metas = dto.metas.orEmpty()
            val entries = metas.mapNotNull { meta ->
                if (!filters.matchesMeta(meta, catalog)) return@mapNotNull null
                meta.toCatalogAnime(catalog)
            }
            val rawKeys = metas.map { meta ->
                val mediaId = meta.id.ifBlank { meta.resolvedImdbId.orEmpty() }
                val mediaType = normalizeCatalogMediaType(meta.type.ifBlank { catalog.type })
                    ?: catalog.type.lowercase(Locale.ROOT)
                "$mediaType:$mediaId"
            }
            CatalogChunk(
                entries = entries,
                rawKeys = rawKeys,
                rawCount = metas.size,
                hasMore = dto.hasMore ?: (metas.size >= PAGE_SIZE),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CatalogChunk(emptyList(), emptyList(), 0, false)
        }
    }

    private fun MetaDto.toCatalogAnime(catalog: CatalogDto): SAnime? {
        val metadataType = type.ifBlank { catalog.type }
        // Strict movie/series validation: a conflicting catalog result is dropped instead of being
        // silently re-labelled as the other media type.
        val normalizedType = catalog.validatedMediaType(type) ?: return null
        val mediaId = id.ifBlank { resolvedImdbId.orEmpty() }
        if (mediaId.isBlank()) return null

        return SAnime.create().apply {
            title = name.ifBlank { mediaId }
            url = mediaUrl(MediaUrl(normalizedType, metadataType, mediaId))
            thumbnail_url = poster
            background_url = background ?: poster
            genre = genres?.takeIf { it.isNotEmpty() }?.joinToString()
            description = metadataDescription(description, releaseInfo, imdbRating)
            fetch_type = defaultFetchTypeForMediaType(normalizedType)
        }
    }

    private suspend fun getCatalogResult(url: HttpUrl, key: String): CatalogListDto {
        catalogCache.get(key)?.let { return it }
        val generation = currentCacheGeneration()
        val result = fetchJsonString(url).parseAs<CatalogListDto>()
        putIfCurrent(generation) { catalogCache.put(key, result) }
        return result
    }

    // =========================== Anime Details ===========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) fetchAnimeDetails(anime) else anime
        val updatedEpisodes = if (fetchEpisodes) fetchAnimeEpisodes(updatedAnime) else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        val resolved = if (fetchDetails || fetchSeasons) resolveMediaUrl(anime) else null
        val updatedAnime = if (fetchDetails && resolved != null) {
            applyMetaToAnime(anime, resolved.media, resolved.meta)
        } else {
            anime
        }
        val seasonList = if (fetchSeasons) {
            if (resolved != null && resolved.media.type == "series" && resolved.media.season == null) {
                buildSeasonList(resolved.meta, resolved.media, includeSpecials = preferences.showSpecials)
            } else {
                emptyList()
            }
        } else {
            seasons
        }
        if (resolved?.media?.type != "series" || resolved.media.season != null) {
            updatedAnime.fetch_type = FetchType.Episodes
        }
        return SAnimeSeasonUpdate(updatedAnime, seasonList)
    }

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime = try {
        val resolved = resolveMediaUrl(anime) ?: return anime
        applyMetaToAnime(anime, resolved.media, resolved.meta)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        anime
    }

    private fun applyMetaToAnime(anime: SAnime, media: MediaUrl, meta: MetaDto): SAnime = anime.apply {
        val isSeasonEntry = media.type == "series" && media.season != null
        if (title.isBlank()) {
            title = if (isSeasonEntry) {
                if (media.season == 0) "Specials" else "Season ${media.season}"
            } else {
                meta.name
            }
        }
        description = metadataDescription(meta.description ?: description, meta.releaseInfo, meta.imdbRating)
        meta.genres?.takeIf { it.isNotEmpty() }?.let { genre = it.joinToString() }
        meta.resolvedAuthor()?.let { author = it }
        meta.cast?.takeIf { it.isNotEmpty() }?.take(5)?.joinToString()?.let { artist = it }
        meta.resolvedStatus().takeIf { it != SAnime.UNKNOWN }?.let { status = it }
        val seasonPoster = media.season?.let { meta.appExtras?.seasonPosters?.get(it.toString()) }
        (seasonPoster ?: meta.poster)?.let { thumbnail_url = it }
        (meta.background ?: meta.poster)?.let { background_url = it }
        season_number = media.season?.toDouble() ?: season_number
        fetch_type = defaultFetchTypeForMediaType(media.type, hasSeason = media.season != null)
    }

    private fun buildSeasonList(
        meta: MetaDto,
        media: MediaUrl,
        includeSpecials: Boolean,
    ): List<SAnime> {
        val seasonNumbers = buildSeasonNumbers(meta, includeSpecials = includeSpecials)
            .ifEmpty { listOf(1) }
        val isStandaloneAnimeEntry = seasonNumbers.size == 1 &&
            ANIME_ID_PREFIX.containsMatchIn(media.baseId) &&
            meta.singleSeasonNumber() == null &&
            meta.name.isNotBlank()
        return seasonNumbers.map { season ->
            SAnime.create().apply {
                title = when {
                    season == 0 -> "Specials"
                    isStandaloneAnimeEntry -> meta.name
                    else -> "Season $season"
                }
                url = mediaUrl(media.copy(season = season, episode = null, videoId = null, absoluteEpisode = null))
                thumbnail_url = meta.appExtras?.seasonPosters?.get(season.toString()) ?: meta.poster
                background_url = meta.background ?: meta.poster
                genre = meta.genres?.takeIf { it.isNotEmpty() }?.joinToString()
                author = meta.resolvedAuthor()
                artist = meta.cast?.take(5)?.joinToString()?.takeIf(String::isNotBlank)
                status = meta.resolvedStatus()
                description = metadataDescription(meta.description, meta.releaseInfo, meta.imdbRating)
                season_number = season.toDouble()
                fetch_type = FetchType.Episodes
            }
        }
    }

    private suspend fun resolveMediaUrl(anime: SAnime): ResolvedMediaIdentity? {
        val resolved = resolveMediaIdentity(
            rawUrl = anime.url,
            title = anime.title,
            fetchCanonicalMeta = ::getCanonicalMetaResult,
            searchCandidatesByTitle = { query ->
                getSearchEntries(query).mapNotNull { entry ->
                    parseMediaUrl(entry.url)?.let { SearchMediaCandidate(entry.title, it) }
                }
            },
            onDiagnostic = ::logMediaResolution,
        ) ?: return null
        resolved.updatedUrl?.let { anime.url = it }
        return resolved
    }

    /**
     * Fetches metadata for the exact canonical id, trying the stored metadata type, its normalized
     * form, and the matching anime.* endpoint. The result must carry the same id and media type.
     */
    private suspend fun getCanonicalMeta(media: MediaUrl): MetaDto? = getCanonicalMetaResult(media).meta

    private suspend fun getCanonicalMetaResult(media: MediaUrl): CanonicalMetaResult {
        val types = buildList {
            add(media.metadataType)
            add(media.type)
            if (ANIME_ID_PREFIX.containsMatchIn(media.baseId)) {
                add(if (media.type == "movie") "anime.movie" else "anime.series")
            }
        }.map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase(Locale.ROOT) }

        var firstFailure: Exception? = null
        var lastMismatchReason: String? = null
        for (type in types) {
            val lookup = getMetaResult(metadataManifestUrl(), type, media.baseId)
            if (lookup.failure != null) {
                if (firstFailure == null || !isTransientNetworkFailure(firstFailure)) {
                    firstFailure = lookup.failure
                }
                continue
            }
            if (lookup.mismatchReason != null) {
                lastMismatchReason = lookup.mismatchReason
            }
            val meta = lookup.meta ?: continue
            val mismatch = mediaIdentityMismatch(media, meta)
            if (mismatch == null) {
                return CanonicalMetaResult(meta = meta)
            }
            lastMismatchReason = mismatch
        }
        return CanonicalMetaResult(
            meta = null,
            failure = firstFailure,
            mismatchReason = lastMismatchReason,
        )
    }

    private fun logMediaResolution(
        source: String,
        requested: MediaUrl?,
        resolved: MediaUrl,
        meta: MetaDto,
    ) {
        if (!preferences.showStreamDiagnostics) return
        Log.d(
            "DuckStreams",
            "media-resolve source=$source requested=${requested?.describeIdentity() ?: "none"} " +
                "resolved=${resolved.describeIdentity()} meta=${meta.id.ifBlank { "blank" }} " +
                "metaType=${normalizeCatalogMediaType(meta.type) ?: meta.type.ifBlank { "blank" }}",
        )
    }

    private suspend fun getPreferredMeta(type: String, id: String): MetaDto? = getMeta(metadataManifestUrl(), type, id)

    private suspend fun getMeta(manifestUrl: String, type: String, id: String): MetaDto? = getMetaResult(manifestUrl, type, id).meta

    private suspend fun getMetaResult(manifestUrl: String, type: String, id: String): CanonicalMetaResult {
        val manifestResult = getManifestResult(manifestUrl)
        val resolved = manifestResult.resolved
            ?: return CanonicalMetaResult(failure = manifestResult.toException())
        if (!resolved.manifest.supports(AddonResource.META, type, id)) {
            return CanonicalMetaResult(
                mismatchReason = describeUnsupportedManifestResource(
                    manifest = resolved.manifest,
                    resourceType = AddonResource.META,
                    entryType = type,
                    id = id,
                    addonLabel = "Metadata addon",
                ),
            )
        }

        val url = resolved.baseUrl.newBuilder()
            .addPathSegment("meta")
            .addPathSegment(type)
            .addPathSegment("$id.json")
            .build()
        // Key by the resolved provider manifest so Cinemeta fallback results never poison AIOMetadata's key.
        val key = metaCacheKey(resolved.manifestUrl, type, id)
        metaCache.get(key)?.let { return CanonicalMetaResult(meta = it) }

        val generation = currentCacheGeneration()
        return try {
            val meta = fetchJsonString(url).parseAs<MetaResultDto>().meta
            if (meta != null) {
                putIfCurrent(generation) { metaCache.put(key, meta) }
            }
            CanonicalMetaResult(meta = meta)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CanonicalMetaResult(failure = e)
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchAnimeEpisodes(anime: SAnime): List<SEpisode> {
        val resolved = resolveMediaUrl(anime)
            ?: throw IllegalStateException("This title has no playable metadata id. Try searching for it again.")
        val media = resolved.media

        if (media.type == "movie") {
            return listOf(
                SEpisode.create().apply {
                    name = "Movie"
                    url = mediaUrl(media.copy(season = null, episode = null))
                    episode_number = 1F
                },
            )
        }

        // Make sure the provider metadata itself carries the requested canonical id/type before
        // any episode numbering happens.
        var meta = verifiedMetaOrThrow(media, resolved.meta)

        var episodeMedia = media
        if (meta.needsAnimeNumbering(media)) {
            val verifiedAnime = findVerifiedAnimeEntry(
                title = meta.name.ifBlank { anime.title },
                currentMeta = meta,
            )
            if (verifiedAnime != null) {
                episodeMedia = verifiedAnime.first
                meta = verifiedAnime.second
            }
        }
        val singleSeason = meta.singleSeasonNumber()
        val episodeOffset = if (singleSeason != null && singleSeason > 1 && meta.isAnime()) {
            priorSeasonEpisodeCount(meta.resolvedImdbId?.let { seriesMeta("series", it) }, singleSeason)
        } else {
            0
        }
        val episodes = buildEpisodeList(
            meta = meta,
            media = episodeMedia,
            includeSpecials = preferences.showSpecials,
            episodeOffset = episodeOffset,
            selectedSeason = media.season,
            groupBySeason = media.season == null,
        )
        if (preferences.showStreamDiagnostics) {
            val absoluteCount = episodes.count { parseMediaUrl(it.url)?.absoluteEpisode != null }
            Log.d(
                "DuckStreams",
                "episode-map media=${episodeMedia.describeIdentity()} meta=${meta.id.ifBlank { "blank" }} " +
                    "metaVideos=${meta.videos.orEmpty().size} regular=${meta.regularEpisodeCount()} " +
                    "absoluteIds=$absoluteCount displayOffset=$episodeOffset episodes=${episodes.size}",
            )
        }
        return episodes.ifEmpty {
            throw IllegalStateException(
                "No episodes found for ${episodeMedia.describeIdentity()}. " +
                    "Refusing to guess an episode mapping.",
            )
        }.asReversed()
    }

    private suspend fun seriesMeta(type: String, baseId: String): MetaDto? = getMeta(metadataManifestUrl(), type, baseId)

    /**
     * A TVDB/IMDb series entry may be upgraded to a series-absolute anime entry only when the
     * candidate is the same canonical title, shares the same normalized IMDb id, supplies
     * series-absolute ids, and covers at least as many regular episodes as the original entry.
     * Title similarity alone is never enough to switch provider identity.
     */
    private suspend fun findVerifiedAnimeEntry(
        title: String,
        currentMeta: MetaDto,
    ): Pair<MediaUrl, MetaDto>? {
        if (title.isBlank() || normalizeImdbId(currentMeta.resolvedImdbId) == null) return null
        val candidates = getSearchEntries(title)
            .filter { it.title.matchesExactTitle(title) }
            .mapNotNull { parseMediaUrl(it.url) }
            .filter { it.type == "series" && ANIME_ID_PREFIX.containsMatchIn(it.baseId) }
            .distinctBy(::catalogIdentityKey)
        for (candidate in candidates) {
            val candidateMeta = getCanonicalMeta(candidate) ?: continue
            if (shouldUpgradeToAbsoluteAnimeMeta(currentMeta, candidateMeta)) {
                return candidate to candidateMeta
            }
        }
        return null
    }

    // ============================== Streams ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterUrl = episode.url,
            hosterName = name,
            videoList = fetchEpisodeVideos(episode),
        ),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    private suspend fun fetchEpisodeVideos(episode: SEpisode): List<Video> {
        val requestGeneration = currentCacheGeneration()
        val media = parseMediaUrl(episode.url)
            ?: throw IllegalStateException("This episode has no playable stream id.")
        if (media.type == "series" && (media.season == null || media.episode == null)) {
            throw IllegalStateException(
                "This episode has no verified season/episode coordinates. Re-open the series to refresh its episode list.",
            )
        }

        if (preferences.streamUrls.isBlank()) {
            throw IllegalStateException("Set your stream manifest URL in $name settings.")
        }

        val addonLoadState = streamManager.loadAddons()
        if (preferences.showStreamDiagnostics) {
            addonLoadState.optionalFailures.forEach { optional ->
                val reason = optional.failure?.summary ?: "unknown error"
                Log.w(
                    "DuckStreams",
                    "optional subtitle addon failed slot=${optional.slotIndex + 1} reason=$reason",
                )
            }
        }
        val addon = addonLoadState.requireStreamAddon()

        if (!addon.manifest.supports(AddonResource.STREAM, media.type, media.streamId)) {
            throw IllegalStateException(
                describeUnsupportedManifestResource(
                    manifest = addon.manifest,
                    resourceType = AddonResource.STREAM,
                    entryType = media.type,
                    id = media.streamId,
                    addonLabel = "Stream addon #1",
                ),
            )
        }

        val streams = fetchStreams(addon, media)
        val requestId = media.streamId
        val expected = expectedEpisode(media)
        if (streams.isEmpty()) {
            throw IllegalStateException(
                "The stream addon returned no streams for ${media.describeIdentity()} " +
                    "(${expected.describe()}) streamId=$requestId. Provider response was empty, not a request failure.",
            )
        }
        val isMovie = media.type == "movie"
        val subtitleBaseUrl = subtitleBaseDirectory(addon.getTransportUrl())
        val rawSummary = summarizeRawStreams(streams)
        val candidates = streams.mapNotNull { stream ->
            stream.toCandidate(expected, isMovie, subtitleBaseUrl)
        }
        val filtered = filterStreamCandidates(
            candidates = candidates,
            options = StreamFilterOptions(
                includeHttpStreams = preferences.includeHttpStreams,
                minResolution = preferences.minResolution,
                showUnverifiedTorrents = preferences.showUnverifiedTorrents,
                isMovie = isMovie,
            ),
        )
        val unique = selectStreamCandidates(filtered.candidates, MAX_STREAMS)
        val stats = filtered.stats
        if (preferences.showStreamDiagnostics) {
            Log.d(
                "DuckStreams",
                "stream-map media=${media.describeIdentity()} expected=[${expected.describe()}] " +
                    "hostEpisode=${episode.episode_number} streamId=$requestId raw=${streams.size} " +
                    "unplayable=${rawSummary.unplayableCount} http=${stats.httpCount} " +
                    "http-dropped-filename-mismatch=${stats.httpMismatchDropped} " +
                    "http-explicit-mismatch=${stats.httpExplicitMismatchDropped} " +
                    "http-unconfirmed=${stats.httpUnconfirmedDropped} " +
                    "http-dropped-pref=${stats.httpHiddenDropped} " +
                    "resolution-dropped=${stats.resolutionDropped} p2p-kept=${stats.p2pKept} " +
                    "p2p-dropped=${stats.p2pDropped} p2p-explicit-mismatch=${stats.p2pExplicitMismatchDropped} final=${unique.size}",
            )
        }

        if (unique.isEmpty()) {
            throw IllegalStateException(
                buildNoVerifiedStreamsMessage(
                    media = media,
                    expected = expected,
                    rawCount = streams.size,
                    rawSummary = rawSummary,
                    stats = stats,
                ),
            )
        }

        val imdbId = resolveImdbId(media)
        val requestIds = subtitleRequestIds(media, imdbId, episode.episode_number)
        val subtitleAddons = buildSubtitleAddons(addonLoadState.subtitleAddons, media, requestIds)
        val releaseExtrasKeys = if (preferences.releaseSubtitleRequests) {
            unique.asSequence()
                .filter { it.attachedSubtitleTracks.isEmpty() }
                .mapNotNull { it.releaseExtras }
                .distinctBy { it.cacheKey() }
                .take(MAX_RELEASE_SUBTITLE_CANDIDATES)
                .toList()
        } else {
            emptyList()
        }
        val streamLanguage = preferences.preferredLanguage
        val subtitleLanguage = preferences.preferredSubtitleLanguage.trim()
            .takeIf(String::isNotBlank) ?: streamLanguage
        val (subtitles, releaseSubtitles) = coroutineScope {
            val shared: Deferred<List<Track>> = async {
                fetchSubtitles(subtitleAddons, media.type, requestIds, null, requestGeneration)
            }
            val targeted: Map<String, Deferred<List<Track>>> = releaseExtrasKeys.associate { extras ->
                extras.cacheKey() to async {
                    fetchSubtitles(subtitleAddons, media.type, requestIds, extras, requestGeneration)
                }
            }
            val resolved: Map<String, List<Track>> = targeted.mapValues { (_, deferred) -> deferred.await() }
            shared.await() to resolved
        }
        if (preferences.showStreamDiagnostics) {
            val attachedCount = unique.sumOf { it.attachedSubtitleTracks.size }
            val targetedCount = releaseSubtitles.values.sumOf { it.size }
            Log.d(
                "DuckStreams",
                "subtitles streamId=$requestId addons=${subtitleAddons.size} attached=$attachedCount " +
                    "targeted=$targetedCount shared=${subtitles.size} language=$subtitleLanguage",
            )
        }
        val preferredFlags = preferredFallbackFlags(
            streamLanguage,
            unique.map { it.video.preferred },
        )
        val episodeLabel = if (media.season != null && media.episode != null) {
            "S${media.season.toString().padStart(2, '0')}E${media.episode.toString().padStart(2, '0')}"
        } else {
            episode.episode_number.takeIf { it % 1F == 0F }?.toInt()?.toString()
                ?: episode.episode_number.toString()
        }
        val absoluteLabel = expected.absolute?.let { " abs=$it" }.orEmpty()
        return unique.mapIndexed { index, candidate ->
            val diagnostics = if (preferences.showStreamDiagnostics) {
                if (preferences.titleStyle == StreamTitleStyle.EMOJI) {
                    "\n📊 $episodeLabel$absoluteLabel  •  id=$requestId"
                } else {
                    "\n$episodeLabel$absoluteLabel  ·  id=$requestId"
                }
            } else {
                ""
            }
            val streamSubtitles = buildList<Track> {
                addAll(candidate.attachedSubtitleTracks)
                candidate.releaseExtras?.let { releaseSubtitles[it.cacheKey()] }?.let { addAll(it) }
            }
            val mergedSubtitles = mergeSubtitleTracks(streamSubtitles, subtitles, subtitleLanguage)
            val subtitleIndicator = subtitleAvailabilityLabel(
                mergedSubtitles,
                subtitleLanguage,
                emoji = preferences.titleStyle == StreamTitleStyle.EMOJI,
            )
            val extraLabel = buildString {
                append(diagnostics)
                if (subtitleIndicator != null) {
                    append('\n')
                    append(subtitleIndicator)
                }
            }
            candidate.video.copy(
                videoTitle = candidate.video.videoTitle + extraLabel,
                preferred = preferredFlags[index],
                subtitleTracks = mergedSubtitles,
            )
        }
    }

    private suspend fun buildSubtitleAddons(
        addons: List<AddonDto>,
        media: MediaUrl,
        requestIds: List<String>,
    ): List<AddonDto> = buildList {
        addAll(addons)
        metadataSubtitleAddon(media, requestIds)?.let(::add)
        if (preferences.externalSubtitles) add(openSubtitlesV3Addon)
    }.distinctBy { it.transportUrl }

    private data class SubtitleRequest(
        val addonBaseUrl: HttpUrl,
        val requestId: String,
        val providerName: String,
    )

    private suspend fun fetchSubtitles(
        subtitleAddons: List<AddonDto>,
        mediaType: String,
        requestIds: List<String>,
        extras: ReleaseSubtitleExtras?,
        requestGeneration: Long,
    ): List<Track> {
        if (currentCacheGeneration() != requestGeneration) return emptyList()
        val normalizedExtras = extras?.normalizedOrNull()
        val requests = buildList {
            for (addon in subtitleAddons) {
                if (normalizedExtras != null && addon.transportUrl == openSubtitlesV3Addon.transportUrl) {
                    // OpenSubtitles v3 ignores release extras; the shared fallback already queried it.
                    continue
                }
                val addonBaseUrl = addon.getTransportUrl()
                for (requestId in requestIds) {
                    if (!addon.manifest.supports(AddonResource.SUBTITLES, mediaType, requestId)) continue
                    add(SubtitleRequest(addonBaseUrl, requestId, addon.manifest.name))
                }
            }
        }

        return requests.mapBounded(MAX_CONCURRENT_SUBTITLE_REQUESTS) { request ->
            if (currentCacheGeneration() != requestGeneration) return@mapBounded emptyList()
            val url = subtitleRequestUrl(
                addonBaseUrl = request.addonBaseUrl,
                mediaType = mediaType,
                requestId = request.requestId,
                extras = normalizedExtras,
            )
            try {
                val key = subtitleCacheKey(
                    addonBaseUrl = request.addonBaseUrl.toString(),
                    mediaType = mediaType,
                    requestId = request.requestId,
                    extras = normalizedExtras,
                )
                getSubtitleTracksCached(url, key, requestGeneration).map { it.withProvider(request.providerName) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: CacheInvalidatedException) {
                emptyList()
            } catch (e: Exception) {
                // A subtitle addon can fail without making a playable stream unavailable.
                if (preferences.showStreamDiagnostics) {
                    Log.w("DuckStreams", "subtitle request failed provider=${request.providerName}: ${describeManifestError(e)}")
                }
                emptyList()
            }
        }.flatten()
    }

    private fun Track.withProvider(provider: String): Track {
        val name = provider.trim().takeIf(String::isNotBlank) ?: return this
        if (lang.contains(name, ignoreCase = true)) return this
        val label = if (lang.endsWith("]")) {
            "${lang.dropLast(1)}, $name]"
        } else {
            "$lang [$name]"
        }
        return Track(url, label)
    }

    private suspend fun getSubtitleTracksCached(
        url: HttpUrl,
        key: String,
        requestGeneration: Long,
    ): List<Track> {
        subtitleCache.get(key)?.let { return it }
        val result = fetchJsonString(
            url,
            shouldContinue = { currentCacheGeneration() == requestGeneration },
        ).parseAs<SubtitleResultDto>()
        val tracks = subtitleTracks(result, url)
        putIfCurrent(requestGeneration) { subtitleCache.put(key, tracks) }
        return tracks
    }

    private suspend fun resolveImdbId(media: MediaUrl): String? {
        normalizeImdbId(media.baseId)?.let { return it }
        normalizeImdbId(media.videoId)?.let { return it }

        return try {
            val meta = getCanonicalMeta(media)
            normalizeImdbId(meta?.resolvedImdbId) ?: normalizeImdbId(meta?.id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun metadataSubtitleAddon(media: MediaUrl, requestIds: List<String>): AddonDto? {
        val manifestUrl = metadataManifestUrl()
        val resolved = getManifest(manifestUrl) ?: return null
        if (requestIds.none { resolved.manifest.supports(AddonResource.SUBTITLES, media.type, it) }) return null
        return AddonDto(transportUrl = resolved.manifestUrl, manifest = resolved.manifest)
    }

    private suspend fun fetchStreams(addon: AddonDto, media: MediaUrl): List<StreamDto> {
        val url = addon.getTransportUrl().newBuilder()
            .addPathSegment("stream")
            .addPathSegment(media.type)
            .addPathSegment("${media.streamId}.json")
            .build()

        val streamHeaders = headers.newBuilder()
            .set("User-Agent", "AIOStreams/DuckStreams")
            .build()
        val key = streamCacheKey(addon.getTransportUrl().toString(), media)

        val generation = currentCacheGeneration()
        return try {
            fetchAndCacheStreams(
                streamCache = streamCache,
                cacheKey = key,
                fetchStreamsJson = { cacheControl ->
                    fetchJsonString(url, streamHeaders, cacheControl = cacheControl)
                },
                parseStreams = { responseText ->
                    parseStreamResponse(responseText, media)
                },
                commitCache = { write -> putIfCurrent(generation, write) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            val rawReason = e.message ?: e::class.simpleName ?: "unknown error"
            val reason = sanitizeDiagnosticText(rawReason).ifEmpty { e::class.simpleName ?: "unknown error" }
            throw IllegalStateException(
                "AIOStreams stream request failed for ${media.type}/${media.streamId}: $reason",
                e,
            )
        }
    }

    private fun StreamDto.toCandidate(
        expected: ExpectedEpisode,
        isMovie: Boolean,
        subtitleBaseUrl: HttpUrl,
    ): StreamCandidate? {
        val videoUrl = toPlayableStreamUrl() ?: return null
        val isTorrent = !videoUrl.startsWith("http://", ignoreCase = true) &&
            !videoUrl.startsWith("https://", ignoreCase = true)
        val episodeStatus = if (isMovie) EpisodeMatchStatus.MATCH else episodeMatchStatus(expected)
        val episodeMatch = isMovie || episodeStatus == EpisodeMatchStatus.MATCH
        val episodeMismatch = !isMovie && episodeStatus == EpisodeMatchStatus.MISMATCH

        val languageTexts = listOfNotNull(name, title, behaviorHints?.filename, description)
        val streamText = languageTexts.joinToString(" ")
        val detectedLanguages = detectStreamLanguages(languageTexts)
        val streamLanguageLabel = languageLabel(detectedLanguages, languageTexts, compact = true)
        val preferredLanguage = preferences.preferredLanguage
        val resolutionLabel = sequenceOf(
            quality?.asText(),
            behaviorHints?.filename,
            name,
            title,
            description,
        ).mapNotNull { it?.let(::detectResolutionLabel) }
            .firstOrNull()

        val resolution = resolutionLabel?.removeSuffix("p")?.toIntOrNull() ?: 0
        val sizeBytes = parseSizeBytes(streamText, behaviorHints?.videoSize)
        val durationSeconds = duration?.asText()?.let(::parseDurationSeconds)
        val calculatedBitrate = sizeBytes?.takeIf { it > 0 }?.let { size ->
            durationSeconds?.takeIf { it > 0 }?.let { duration -> size * 8.0 / duration / 1_000_000.0 }
        }
        val bitrateMbps = calculatedBitrate ?: parseBitrateMbps(streamText)
        val releaseGroup = streamReleaseGroup(this)
        val indexer = streamIndexer(this)
        val qualityLabel = resolutionLabel?.let(::displayQuality)
        val bitrateLabel = bitrateMbps?.let(::formatBitrateMbps)
        val formatLabel = FORMAT_REGEX.find(streamText)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
            ?: videoUrl.toHttpUrlOrNull()?.encodedPath?.substringAfterLast('.', "")
                ?.takeIf { it.matches(FORMAT_EXTENSION_REGEX) }
                ?.uppercase(Locale.ROOT)
        val videoTitle = formatStreamVideoTitle(
            releaseGroup = releaseGroup,
            indexer = indexer,
            resolution = qualityLabel,
            bitrate = bitrateLabel,
            size = sizeBytes?.takeIf { it > 0 }?.let(::formatReadableSize),
            format = formatLabel,
            language = streamLanguageLabel,
            isTorrent = isTorrent,
            style = preferences.titleStyle,
        ) + if (isTorrent && !episodeMatch && preferences.showUnverifiedTorrents) {
            if (preferences.titleStyle == StreamTitleStyle.EMOJI) "  •  ⚠️ Unverified" else "  ·  △ Unverified"
        } else {
            ""
        }

        val videoHeaders = try {
            behaviorHints?.proxyHeaders?.request?.toHeaders()
        } catch (_: Exception) {
            null
        }

        return StreamCandidate(
            video = Video(
                videoUrl = videoUrl,
                videoTitle = videoTitle,
                resolution = resolution.takeIf { it > 0 },
                headers = videoHeaders,
                preferred = preferredLanguage.isNotBlank() &&
                    preferredLanguageMatches(detectedLanguages, preferredLanguage),
            ),
            infoHash = infoHash,
            resolution = resolution,
            bitrateMbps = bitrateMbps,
            sizeBytes = sizeBytes,
            isTorrent = isTorrent,
            episodeMatch = episodeMatch,
            httpEpisodeAccepted = acceptsAsHttpEpisode(expected, isMovie),
            episodeMismatch = episodeMismatch,
            fileIdx = streamData?.torrent?.fileIdx ?: fileIdx,
            languageKey = detectedLanguages.joinToString(",") { it.code },
            attachedSubtitleTracks = subtitleTracks(subtitles, subtitleBaseUrl),
            releaseExtras = releaseSubtitleExtras(),
        )
    }

    private fun JsonElement.asText(): String? = (this as? JsonPrimitive)?.contentOrNull

    // ============================= Utilities =============================

    private fun metadataManifestUrl(): String = normalizeManifestUrl(preferences.metaManifest)
        ?.takeUnless { it == LEGACY_CINEMETA_MANIFEST }
        ?: DEFAULT_META_MANIFEST

    private fun manifestBaseUrl(manifestUrl: String): HttpUrl? {
        val url = manifestUrl.toHttpUrlOrNull() ?: return null
        if (url.pathSize == 0) return null

        return url.newBuilder()
            .fragment(null)
            .removePathSegment(url.pathSize - 1)
            .build()
    }

    private suspend fun fetchJsonString(
        url: HttpUrl,
        requestHeaders: Headers = headers,
        cacheControl: CacheControl? = null,
        markRefreshedOnSuccess: Boolean = true,
        shouldContinue: () -> Boolean = { true },
    ): String {
        val epoch = httpCacheBypass.currentEpoch()
        val urlKey = url.toString()
        val effectiveCacheControl = cacheControl ?: httpCacheBypass.cacheControlFor(urlKey)
        var lastFailure: Exception? = null
        for (attempt in 0 until REQUEST_ATTEMPTS) {
            if (!shouldContinue()) {
                throw CacheInvalidatedException()
            }
            try {
                val response = if (effectiveCacheControl != null) {
                    client.get(url, requestHeaders, effectiveCacheControl)
                } else {
                    client.get(url, requestHeaders)
                }
                return response.use { it.body.string() }.also {
                    if (cacheControl == null && markRefreshedOnSuccess) {
                        httpCacheBypass.markRefreshed(urlKey, epoch)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
                if (!isTransientNetworkFailure(e)) throw e
                if (attempt + 1 < REQUEST_ATTEMPTS) {
                    if (!shouldContinue()) {
                        throw CacheInvalidatedException()
                    }
                    delay(RETRY_BASE_DELAY_MS * (attempt + 1))
                }
            }
        }
        throw lastFailure ?: IllegalStateException("Request failed for ${url.host}")
    }

    private suspend fun getManifest(manifestUrl: String): ResolvedManifest? = getManifestResult(manifestUrl).resolved

    private suspend fun getManifestResult(manifestUrl: String): ManifestLoadResult {
        manifestCache.get(manifestUrl)?.let { return ManifestLoadResult(resolved = it) }
        if (manifestUrl.isBlank()) {
            return ManifestLoadResult(
                failure = ManifestFailure(
                    kind = ManifestFailureKind.MISSING,
                    summary = "No metadata manifest URL configured",
                ),
            )
        }
        val normalized = normalizeManifestUrl(manifestUrl)
        val url = normalized?.toHttpUrlOrNull()
        val base = normalized?.let(::manifestBaseUrl)
        if (url == null || base == null) {
            val invalidCause = IllegalArgumentException("Invalid metadata manifest URL")
            return ManifestLoadResult(
                failure = ManifestFailure(
                    kind = ManifestFailureKind.INVALID_URL,
                    summary = "Must be https://.../manifest.json or stremio://.../manifest.json",
                    cause = invalidCause,
                ),
            )
        }

        val epoch = httpCacheBypass.currentEpoch()
        val generation = currentCacheGeneration()
        return try {
            val manifest = parseManifestJson(fetchJsonString(url, markRefreshedOnSuccess = false))
            httpCacheBypass.markRefreshed(url.toString(), epoch)
            val resolved = ResolvedManifest(normalized, base, manifest)
            putIfCurrent(generation) { manifestCache.put(manifestUrl, resolved) }
            ManifestLoadResult(resolved = resolved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val primaryFailure = classifyManifestFailure(e)
            // If the default metadata provider is unreachable, fall back to the built-in Cinemeta
            // manifest so title details and catalogs still work instead of leaving the source blank.
            if (manifestUrl == DEFAULT_META_MANIFEST) {
                fetchFallbackManifestResult(manifestUrl, primaryFailure)
            } else {
                ManifestLoadResult(failure = primaryFailure)
            }
        }
    }

    private suspend fun fetchFallbackManifestResult(
        manifestUrl: String,
        primaryFailure: ManifestFailure,
    ): ManifestLoadResult {
        val fallbackUrl = LEGACY_CINEMETA_MANIFEST.toHttpUrlOrNull()
        val fallbackBase = manifestBaseUrl(LEGACY_CINEMETA_MANIFEST)
        if (fallbackUrl == null || fallbackBase == null) {
            return ManifestLoadResult(failure = primaryFailure)
        }
        val epoch = httpCacheBypass.currentEpoch()
        val generation = currentCacheGeneration()
        return try {
            val fallback = parseManifestJson(fetchJsonString(fallbackUrl, markRefreshedOnSuccess = false))
            httpCacheBypass.markRefreshed(fallbackUrl.toString(), epoch)
            val resolved = ResolvedManifest(LEGACY_CINEMETA_MANIFEST, fallbackBase, fallback)
            putIfCurrent(generation) {
                // Keep the fallback short-lived so a brief AIOMetadata outage does not pin Cinemeta
                // for the full manifest TTL; the next request after a minute retries the primary.
                manifestCache.put(manifestUrl, resolved, FALLBACK_MANIFEST_CACHE_TTL_MS)
            }
            ManifestLoadResult(resolved = resolved)
        } catch (e: CancellationException) {
            throw e
        } catch (fallbackError: Exception) {
            val fallbackFailure = classifyManifestFailure(fallbackError)
            ManifestLoadResult(
                failure = primaryFailure.copy(
                    summary = "${primaryFailure.summary}; Cinemeta fallback failed (${fallbackFailure.summary})",
                ),
            )
        }
    }

    private class CacheInvalidatedException : Exception()

    private fun currentCacheGeneration(): Long = synchronized(cacheLock) { cacheGeneration }

    private inline fun putIfCurrent(generation: Long, write: () -> Unit) {
        synchronized(cacheLock) {
            if (cacheGeneration == generation) {
                write()
            }
        }
    }

    private fun clearSessionCaches() {
        synchronized(cacheLock) {
            cacheGeneration++
            manifestCache.clear()
            metaCache.clear()
            catalogCache.clear()
            streamCache.clear()
            subtitleCache.clear()
            streamManager.invalidate()
            httpCacheBypass.invalidateAll()
        }
    }

    // ============================ Preferences ============================

    private val streamUrlsDelegate = preferences.delegate(PREF_STREAMS_KEY, "")
    private var SharedPreferences.streamUrls by streamUrlsDelegate

    private val streamManager by lazy { AddonManager(streamUrlsDelegate) }

    private var SharedPreferences.metaManifest by preferences.delegate(
        PREF_META_KEY,
        DEFAULT_META_MANIFEST,
    )

    private var SharedPreferences.preferredLanguage by preferences.delegate(PREF_LANGUAGE_KEY, "en")
    private var SharedPreferences.preferredSubtitleLanguage by preferences.delegate(PREF_SUBTITLE_LANGUAGE_KEY, "")

    private var SharedPreferences.titleStyleName by preferences.delegate(PREF_TITLE_STYLE_KEY, TITLE_STYLE_MINIMAL)
    private val SharedPreferences.titleStyle: StreamTitleStyle
        get() = if (titleStyleName == TITLE_STYLE_EMOJI) StreamTitleStyle.EMOJI else StreamTitleStyle.MINIMAL
    private var SharedPreferences.showStreamDiagnostics by preferences.delegate(PREF_DIAGNOSTICS_KEY, false)

    private var SharedPreferences.showUnverifiedTorrents by preferences.delegate(PREF_UNVERIFIED_TORRENTS_KEY, false)
    private var SharedPreferences.externalSubtitles by preferences.delegate(PREF_EXTERNAL_SUBTITLES_KEY, true)
    private var SharedPreferences.releaseSubtitleRequests by preferences.delegate(PREF_RELEASE_SUBTITLES_KEY, true)
    private var SharedPreferences.includeHttpStreams by preferences.delegate(PREF_INCLUDE_HTTP_KEY, true)
    private var SharedPreferences.showSpecials by preferences.delegate(PREF_SPECIALS_KEY, false)
    private var SharedPreferences.minResolutionName by preferences.delegate(PREF_MIN_RESOLUTION_KEY, MIN_RESOLUTION_ANY)
    private val SharedPreferences.minResolution: Int
        get() = minResolutionName.toIntOrNull() ?: 0

    private val cacheLock = Any()
    private var cacheGeneration = 0L
    private val manifestCache = TtlCache<String, ResolvedManifest>(MANIFEST_CACHE_TTL_MS, 16)
    private val metaCache = TtlCache<String, MetaDto>(META_CACHE_TTL_MS, 64)
    private val catalogCache = TtlCache<String, CatalogListDto>(CATALOG_CACHE_TTL_MS, 64)
    private val streamCache = TtlCache<String, List<StreamDto>>(STREAM_CACHE_TTL_MS, 32)
    private val subtitleCache = TtlCache<String, List<Track>>(SUBTITLE_CACHE_TTL_MS, 128)
    private val httpCacheBypass = SessionHttpCacheController()
    private val manifestTestScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val isValidManifestLines: (String) -> Boolean = { value ->
            value.isBlank() || value.lineSequence()
                .filter { it.isNotBlank() }
                .all { normalizeManifestUrl(it) != null }
        }
        val isValidManifest: (String) -> Boolean = { value ->
            value.isBlank() || normalizeManifestUrl(value) != null
        }
        val isValidLanguage: (String) -> Boolean = { value -> isValidLanguageTag(value) }
        val isValidSubtitleLanguages: (String) -> Boolean = { value -> isValidLanguagePriorityList(value) }

        screen.addEditTextPreference(
            key = PREF_STREAMS_KEY,
            default = "",
            title = "Duck Streams manifest URL",
            summary = "Not configured",
            getSummary = {
                if (it.isBlank()) "Not configured" else "Configured"
            },
            dialogMessage = "One https://.../manifest.json URL per line. The first supplies streams; all are checked for subtitles. OpenSubtitles is used as a fallback when enabled.",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            validate = isValidManifestLines,
            validationMessage = {
                "Every line must be an https://.../manifest.json URL. stremio:// is also accepted."
            },
            allowBlank = true,
            onComplete = { clearSessionCaches() },
        )

        screen.addEditTextPreference(
            key = PREF_LANGUAGE_KEY,
            default = "en",
            title = "Preferred language",
            summary = "English (en)",
            getSummary = { value ->
                value.trim().takeIf { it.isNotBlank() }?.let { "Prefer $it" } ?: "No language preference"
            },
            dialogMessage = "Enter a language code (en, ja, pt-BR). Matching streams and subtitles are prioritized. " +
                "Leave blank to disable language prioritization.",
            inputType = InputType.TYPE_CLASS_TEXT,
            validate = isValidLanguage,
            validationMessage = { "Enter a language code such as en, ja, or pt-BR." },
            allowBlank = true,
            onComplete = { clearSessionCaches() },
        )

        screen.addEditTextPreference(
            key = PREF_SUBTITLE_LANGUAGE_KEY,
            default = "",
            title = "Preferred subtitle language",
            summary = "Same as stream language",
            getSummary = { value ->
                value.trim().takeIf { it.isNotBlank() }?.let { "Prefer subtitles in $it" } ?: "Same as stream language"
            },
            dialogMessage = "Optional subtitle language priority list (en, ja, pt-BR). " +
                "Earlier languages are ordered first. Leave blank to use the stream language preference.",
            inputType = InputType.TYPE_CLASS_TEXT,
            validate = isValidSubtitleLanguages,
            validationMessage = { "Enter language codes separated by commas, such as en, ja, or pt-BR." },
            allowBlank = true,
            onComplete = { clearSessionCaches() },
        )

        screen.addListPreference(
            key = PREF_TITLE_STYLE_KEY,
            default = TITLE_STYLE_MINIMAL,
            title = "Stream title style",
            summary = "%s",
            entries = listOf("Minimal (iOS-style)", "Emoji"),
            entryValues = listOf(TITLE_STYLE_MINIMAL, TITLE_STYLE_EMOJI),
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_DIAGNOSTICS_KEY,
            default = false,
            title = "Show stream diagnostics",
            summary = "Log stream/subtitle decisions and append episode ids to labels",
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_UNVERIFIED_TORRENTS_KEY,
            default = false,
            title = "Show unverified torrents",
            summary = "Include torrents whose filename does not confirm the selected episode",
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_EXTERNAL_SUBTITLES_KEY,
            default = true,
            title = "OpenSubtitles v3 fallback",
            summary = "Also query OpenSubtitles v3 alongside configured add-ons",
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_RELEASE_SUBTITLES_KEY,
            default = true,
            title = "Release-specific subtitle requests",
            summary = "Send stream filename/hash/size to subtitle add-ons for closer matches",
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_INCLUDE_HTTP_KEY,
            default = true,
            title = "Show HTTP streams",
            summary = "Include direct HTTP/debrid streams alongside torrents",
            onComplete = { clearSessionCaches() },
        )

        screen.addListPreference(
            key = PREF_MIN_RESOLUTION_KEY,
            default = MIN_RESOLUTION_ANY,
            title = "Minimum stream resolution",
            summary = "%s",
            entries = listOf("Any resolution", "720p and above", "1080p and above", "2160p (4K) only"),
            entryValues = listOf(MIN_RESOLUTION_ANY, "720", "1080", "2160"),
            onComplete = { clearSessionCaches() },
        )

        screen.addSwitchPreference(
            key = PREF_SPECIALS_KEY,
            default = false,
            title = "Show anime specials",
            summary = "Append season-0 OVAs/specials after regular episodes",
            onComplete = { clearSessionCaches() },
        )

        screen.addEditTextPreference(
            key = PREF_META_KEY,
            default = DEFAULT_META_MANIFEST,
            title = "Metadata manifest URL",
            summary = "Using AIOMetadata",
            getSummary = {
                if (it.isBlank() || it.trim() == DEFAULT_META_MANIFEST) "Using AIOMetadata" else "Configured"
            },
            dialogMessage = "Leave blank to use AIOMetadata. Only https://.../manifest.json URLs are accepted.",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            validate = isValidManifest,
            validationMessage = {
                "Enter an https://.../manifest.json URL or leave blank for AIOMetadata."
            },
            allowBlank = true,
            onComplete = { clearSessionCaches() },
        )

        val testManifestsPreference = Preference(screen.context).apply {
            key = PREF_TEST_MANIFESTS_KEY
            title = "Test manifests"
            summary = "Check configured stream, subtitle, and metadata add-ons"
            setOnPreferenceClickListener { preference ->
                preference.summary = "Testing manifests..."
                preference.isEnabled = false
                val context = preference.context
                manifestTestScope.launch {
                    val entries = try {
                        testConfiguredManifests()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        listOf(ManifestTestEntry("Manifests", "", error = describeManifestError(e)))
                    }
                    val loaded = entries.count { it.error == null }
                    val report = formatManifestTestReport(entries)
                    withContext(Dispatchers.Main.immediate) {
                        preference.summary = "Last test: $loaded/${entries.size} loaded"
                        preference.isEnabled = true
                        showManifestTestReport(context, report)
                    }
                }
                true
            }
        }
        screen.addPreference(testManifestsPreference)
    }

    private suspend fun testConfiguredManifests(): List<ManifestTestEntry> {
        val targets = buildList {
            val streamSlots = parseStreamAddonSlotSpecs(preferences.streamUrls)
            if (streamSlots.isEmpty()) {
                add(ManifestTestEntry("Stream manifest", "", error = "No stream manifest URL configured"))
            } else {
                streamSlots.forEach { slot ->
                    val roleLabel = if (slot.role == AddonRole.STREAM) {
                        "Stream manifest 1"
                    } else {
                        "Subtitle manifest ${slot.slotIndex + 1}"
                    }
                    if (slot.normalizedUrl == null) {
                        add(
                            ManifestTestEntry(
                                label = roleLabel,
                                url = "",
                                error = "Invalid manifest URL (expected https://.../manifest.json)",
                            ),
                        )
                    } else {
                        add(ManifestTestEntry(roleLabel, slot.normalizedUrl))
                    }
                }
            }
            add(ManifestTestEntry("Metadata manifest", metadataManifestUrl()))
            if (preferences.externalSubtitles) {
                add(ManifestTestEntry("OpenSubtitles v3", OPEN_SUBTITLES_V3_MANIFEST))
            }
        }

        return targets.mapBounded(MAX_CONCURRENT_MANIFESTS_TEST) { target ->
            if (target.error != null) return@mapBounded target
            val url = target.url.toHttpUrlOrNull()
            if (url == null) return@mapBounded target.copy(error = "Invalid URL")
            try {
                val manifest = parseManifestJson(fetchJsonString(url, cacheControl = CacheControl.FORCE_NETWORK))
                target.copy(
                    name = manifest.name,
                    capabilities = manifestCapabilities(manifest),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                target.copy(error = describeManifestError(e))
            }
        }
    }

    private fun showManifestTestReport(context: Context, report: String) {
        val activity = context.findActivity()
        if (activity != null && (activity.isFinishing || activity.isDestroyed)) return
        try {
            AlertDialog.Builder(context)
                .setTitle("Manifest test results")
                .setMessage(report)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } catch (_: Exception) {
            // The settings screen may have been closed while the test was running.
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private data class ManifestLoadResult(
        val resolved: ResolvedManifest? = null,
        val failure: ManifestFailure? = null,
    ) {
        fun toException(): IllegalStateException? {
            val err = failure ?: return null
            return IllegalStateException(
                "Metadata manifest load failed (${err.kind.label}: ${err.summary})",
                err.cause,
            )
        }
    }

    private data class ResolvedManifest(
        val manifestUrl: String,
        val baseUrl: HttpUrl,
        val manifest: ManifestDto,
    )

    companion object {
        private const val PREF_STREAMS_KEY = "pref_streams"
        private const val PREF_META_KEY = "pref_meta"
        private const val PREF_LANGUAGE_KEY = "pref_language"
        private const val PREF_SUBTITLE_LANGUAGE_KEY = "pref_subtitle_language"
        private const val PREF_TITLE_STYLE_KEY = "pref_title_style"
        private const val TITLE_STYLE_MINIMAL = "minimal"
        private const val TITLE_STYLE_EMOJI = "emoji"
        private const val PREF_DIAGNOSTICS_KEY = "pref_stream_diagnostics"
        private const val PREF_UNVERIFIED_TORRENTS_KEY = "pref_unverified_torrents"
        private const val PREF_EXTERNAL_SUBTITLES_KEY = "pref_external_subtitles"
        private const val PREF_RELEASE_SUBTITLES_KEY = "pref_release_subtitles"
        private const val PREF_INCLUDE_HTTP_KEY = "pref_include_http_streams"
        private const val PREF_SPECIALS_KEY = "pref_show_specials"
        private const val PREF_MIN_RESOLUTION_KEY = "pref_min_resolution"
        private const val PREF_TEST_MANIFESTS_KEY = "pref_test_manifests"
        private const val MIN_RESOLUTION_ANY = "any"
        private const val DEFAULT_META_MANIFEST = "https://aiometadata.elfhosted.com/stremio/fd14ca8b-cb32-40ec-9752-35a2c561f51c/manifest.json"
        private const val LEGACY_CINEMETA_MANIFEST = "https://v3-cinemeta.strem.io/manifest.json"
        private const val PAGE_SIZE = 40
        private const val MAX_STREAMS = 300
        private const val MAX_RELEASE_SUBTITLE_CANDIDATES = 3
        private const val MAX_CONCURRENT_CATALOGS = 4
        private const val MAX_CONCURRENT_SUBTITLE_REQUESTS = 6
        private const val REQUEST_ATTEMPTS = 2
        private const val RETRY_BASE_DELAY_MS = 350L
        private const val MANIFEST_CACHE_TTL_MS = 15 * 60 * 1000L
        private const val FALLBACK_MANIFEST_CACHE_TTL_MS = 60 * 1000L
        private const val MAX_CONCURRENT_MANIFESTS_TEST = 4
        private const val META_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val CATALOG_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val STREAM_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val SUBTITLE_CACHE_TTL_MS = 10 * 60 * 1000L

        private val FORMAT_REGEX = Regex("(?i)\\b(mkv|mp4|webm|avi|mov|m3u8)\\b")
        private val FORMAT_EXTENSION_REGEX = Regex("(?i)(mkv|mp4|webm|avi|mov|m3u8)")
    }
}
