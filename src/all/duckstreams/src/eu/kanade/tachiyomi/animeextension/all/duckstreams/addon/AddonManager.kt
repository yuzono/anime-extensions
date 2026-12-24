package eu.kanade.tachiyomi.animeextension.all.duckstreams.addon

import eu.kanade.tachiyomi.animeextension.all.duckstreams.ManifestFailure
import eu.kanade.tachiyomi.animeextension.all.duckstreams.ManifestFailureKind
import eu.kanade.tachiyomi.animeextension.all.duckstreams.addon.dto.AddonDto
import eu.kanade.tachiyomi.animeextension.all.duckstreams.classifyManifestFailure
import eu.kanade.tachiyomi.animeextension.all.duckstreams.mapBounded
import eu.kanade.tachiyomi.animeextension.all.duckstreams.normalizeManifestUrl
import eu.kanade.tachiyomi.animeextension.all.duckstreams.parseManifestJson
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.utils.PreferenceDelegate
import keiyoushi.utils.jsonInstance
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import okhttp3.CacheControl

enum class AddonRole {
    STREAM,
    SUBTITLE,
}

internal data class AddonSlotSpec(
    val slotIndex: Int,
    val role: AddonRole,
    val normalizedUrl: String?,
)

internal data class AddonSlotResult(
    val slotIndex: Int,
    val role: AddonRole,
    val transportUrl: String? = null,
    val addon: AddonDto? = null,
    val failure: ManifestFailure? = null,
)

internal data class AddonLoadResult(
    val entries: List<AddonSlotResult> = emptyList(),
) {
    val primaryStreamEntry: AddonSlotResult?
        get() = entries.firstOrNull { it.role == AddonRole.STREAM }

    val streamAddon: AddonDto?
        get() = primaryStreamEntry?.addon

    val streamFailure: ManifestFailure?
        get() = primaryStreamEntry?.failure

    val subtitleAddons: List<AddonDto>
        get() = entries.mapNotNull { it.addon }

    val optionalFailures: List<AddonSlotResult>
        get() = entries.filter { it.role == AddonRole.SUBTITLE && it.failure != null }

    fun requireStreamAddon(): AddonDto {
        val primary = primaryStreamEntry
            ?: throw IllegalStateException("No stream manifest URL configured. Set your stream manifest URL in extension settings.")
        primary.addon?.let { return it }
        val failure = primary.failure
        val detail = failure?.let { "${it.kind.label}: ${it.summary}" } ?: "Unknown error"
        throw IllegalStateException(
            "Could not load stream manifest #1 ($detail). Check your stream addon URL and connection.",
            failure?.cause,
        )
    }
}

/**
 * Parses configured lines while preserving line 1 in [AddonRole.STREAM] even when it contains an
 * invalid URL, so secondary subtitle manifests cannot shift into slot 0.
 */
internal fun parseStreamAddonSlotSpecs(rawPrefs: String): List<AddonSlotSpec> {
    val lines = rawPrefs.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return emptyList()

    val seenUrls = HashSet<String>()
    return buildList {
        lines.forEachIndexed { index, rawLine ->
            val role = if (index == 0) AddonRole.STREAM else AddonRole.SUBTITLE
            val normalized = normalizeManifestUrl(rawLine)
            if (normalized != null && !seenUrls.add(normalized)) {
                return@forEachIndexed
            }
            add(
                AddonSlotSpec(
                    slotIndex = size,
                    role = role,
                    normalizedUrl = normalized,
                ),
            )
        }
    }
}

/**
 * Resolves configured Stremio addon manifests. Results preserve configured roles and failure
 * diagnostics, and are cached per preference value with a TTL when loading completes cleanly.
 */
class AddonManager internal constructor(
    private val readAddonsPref: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(addonDelegate: PreferenceDelegate<String>) : this(
        readAddonsPref = {
            val value by addonDelegate
            value
        },
    )

    private val lock = Any()
    private var cachedPrefValue: String? = null
    private var cachedAt = 0L
    private var cachedState: AddonLoadResult? = null
    private var bypassHttpCacheNextLoad = false
    private var cacheGeneration = 0L

    context(source: AniSource)
    internal suspend fun loadAddons(): AddonLoadResult = loadAddonsWithCacheControl(
        fetchManifestText = { manifestUrl, forceNetwork ->
            val response = if (forceNetwork) {
                source.client.get(manifestUrl, source.headers, CacheControl.FORCE_NETWORK)
            } else {
                source.client.get(manifestUrl)
            }
            response.use { it.body.string() }
        },
        json = jsonInstance,
    )

    internal suspend fun loadAddons(
        fetchManifestText: suspend (String) -> String,
        json: Json = jsonInstance,
    ): AddonLoadResult = loadAddonsWithCacheControl(
        fetchManifestText = { manifestUrl, _ -> fetchManifestText(manifestUrl) },
        json = json,
    )

    internal suspend fun loadAddonsWithCacheControl(
        fetchManifestText: suspend (url: String, forceNetwork: Boolean) -> String,
        json: Json = jsonInstance,
    ): AddonLoadResult {
        val value = readAddonsPref()
        val now = clock()
        var forceNetwork = false
        val generation = synchronized(lock) {
            val cached = cachedState
            if (value == cachedPrefValue && cached != null && now - cachedAt < CACHE_TTL_MS) {
                return cached
            }
            forceNetwork = bypassHttpCacheNextLoad
            cacheGeneration
        }

        val fetched = loadFromPref(value, forceNetwork, fetchManifestText, json)
        synchronized(lock) {
            // Do not commit results from a load that started before invalidate() ran.
            if (generation != cacheGeneration) {
                return fetched
            }
            // Only cache blank configs or clean loads; never pin failed primary/optional manifest
            // requests across retries. Keep HTTP cache bypass armed after failures so retries do not
            // receive stale cached error JSON from OkHttp.
            val allClean = fetched.entries.none { it.failure != null }
            if (value.isBlank() || (fetched.streamAddon != null && allClean)) {
                cachedState = fetched
                cachedPrefValue = value
                cachedAt = now
                bypassHttpCacheNextLoad = false
            } else {
                bypassHttpCacheNextLoad = true
            }
        }
        return fetched
    }

    /**
     * Returns loaded addons only when the primary stream slot succeeded. A failed primary manifest
     * must never promote a secondary subtitle manifest into position 0.
     */
    context(source: AniSource)
    suspend fun getAddons(): List<AddonDto> {
        val state = loadAddons()
        return if (state.streamAddon == null) emptyList() else state.entries.mapNotNull { it.addon }
    }

    fun invalidate() {
        synchronized(lock) {
            cacheGeneration++
            cachedPrefValue = null
            cachedAt = 0L
            cachedState = null
            bypassHttpCacheNextLoad = true
        }
    }

    private suspend fun loadFromPref(
        addons: String,
        forceNetwork: Boolean,
        fetchManifestText: suspend (String, Boolean) -> String,
        json: Json,
    ): AddonLoadResult {
        val specs = parseStreamAddonSlotSpecs(addons)
        if (specs.isEmpty()) return AddonLoadResult()

        val results = specs.mapBounded(MAX_CONCURRENT_MANIFESTS) { spec ->
            val manifestUrl = spec.normalizedUrl
            if (manifestUrl == null) {
                val invalidCause = IllegalArgumentException("Invalid manifest URL")
                return@mapBounded AddonSlotResult(
                    slotIndex = spec.slotIndex,
                    role = spec.role,
                    failure = ManifestFailure(
                        kind = ManifestFailureKind.INVALID_URL,
                        summary = "Must be https://.../manifest.json or stremio://.../manifest.json",
                        cause = invalidCause,
                    ),
                )
            }

            try {
                val manifest = parseManifestJson(fetchManifestText(manifestUrl, forceNetwork), json)
                AddonSlotResult(
                    slotIndex = spec.slotIndex,
                    role = spec.role,
                    transportUrl = manifestUrl,
                    addon = AddonDto(
                        transportUrl = manifestUrl,
                        manifest = manifest,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AddonSlotResult(
                    slotIndex = spec.slotIndex,
                    role = spec.role,
                    transportUrl = manifestUrl,
                    failure = classifyManifestFailure(e),
                )
            }
        }
        return AddonLoadResult(entries = results)
    }

    private companion object {
        const val CACHE_TTL_MS = 15 * 60 * 1000L
        const val MAX_CONCURRENT_MANIFESTS = 6
    }
}
