package eu.kanade.tachiyomi.animeextension.en.gotaku

import android.content.SharedPreferences
import android.util.Log
import android.util.LruCache
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.get
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@Source
abstract class Gotaku :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val apiUrl: String get() = "$baseUrl/api/v1"

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val latestTrack: String
        get() = preferences.getString(PREF_LATEST_TRACK_KEY, PREF_LATEST_TRACK_DEFAULT) ?: PREF_LATEST_TRACK_DEFAULT

    private val preferRomajiTitles: Boolean
        get() = preferences.getString(PREF_TITLE_LANG_KEY, PREF_TITLE_LANG_DEFAULT) == PREF_TITLE_LANG_ROMAJI

    private val preferredQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

    private val preferredServer: String
        get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT

    private val preferredServerType: String
        get() = if (showDownloads) "download" else "embed"

    private val preferredAudio: String
        get() = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT

    private val excludedAudioTypes: Set<String>
        get() = preferences.getStringSet(PREF_AUDIO_EXCLUDE_KEY, emptySet()) ?: emptySet()

    private val showDownloads: Boolean
        get() = preferences.getBoolean(PREF_SHOW_DOWNLOADS_KEY, PREF_SHOW_DOWNLOADS_DEFAULT)

    private val hideNsfw: Boolean
        get() = preferences.getBoolean(PREF_HIDE_NSFW_KEY, PREF_HIDE_NSFW_DEFAULT)

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(5) { it.host == baseUrl.toHttpUrl().host }

    private val gotakuStream = GotakuStreamInterceptor({ headers }, { baseUrl })

    override val streamInterceptors: List<StreamInterceptor> = listOf(gotakuStream)

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val detailCache by lazy { LruCache<String, DetailsDataDto>(8) }

    private val dateFormatLock = Any()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun apiHeaders(referer: String = baseUrl): Headers = headers.newBuilder()
        .set("Accept", "application/json")
        .set("Accept-Language", "en-US,en;q=0.9")
        .set("Referer", referer)
        .set("Sec-Fetch-Dest", "empty")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Site", "same-origin")
        .build()

    /** Reads at most [limit] bytes; null if the body is larger (never buffers an oversized response). */
    private fun Response.readBodyBounded(limit: Int): ByteArray? = try {
        use {
            val source = it.body.source()
            source.request((limit + 1).toLong())
            if (source.buffer.size > limit) {
                Log.w("Gotaku", "Oversized body (${it.body.contentLength()}B) — refusing")
                return@use null
            }
            source.readByteArray()
        }
    } catch (_: Exception) {
        null
    }

    private fun Response.readBodyBoundedString(limit: Int): String? = readBodyBounded(limit)?.let { String(it, Charsets.UTF_8) }

    private val sync by lazy { GotakuSync(preferences, baseUrl, headers, client) }

    private val credentials: GotakuSync.GotakuCredentials
        get() {
            ensureSync()
            return sync.readStoredCredentials() ?: GotakuSync.GotakuCredentials(
                Crypto.DEFAULT_API_VERSION,
                Crypto.DEFAULT_API_SEED,
                "api-seal|v1",
            )
        }

    @Volatile private var initialSyncStarted = false

    @Synchronized
    private fun ensureSync() {
        if (!initialSyncStarted) {
            initialSyncStarted = true
            // Learn the exact build (k) and seed the site is currently serving,
            // so refresh right away and then re-sync every 30 minutes.
            val executor = credentialSyncExecutor
            val syncRef = WeakReference(sync)
            val futureRef = AtomicReference<ScheduledFuture<*>?>(null)

            val runSync: () -> Unit = {
                syncRef.get()?.let { s -> runCatching { s.sync(force = true, replaceStored = false) } }
            }
            executor.execute(runSync)
            futureRef.set(
                executor.scheduleWithFixedDelay(
                    {
                        if (syncRef.get() == null) {
                            releaseCredentialLoop(futureRef, executor)
                        } else {
                            runSync()
                        }
                    },
                    CREDENTIAL_REFRESH_INTERVAL_MS,
                    CREDENTIAL_REFRESH_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                ),
            )
        }
    }

    private val credentialSyncExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GotakuCredSync").apply { isDaemon = true }
        }
    }

    /** GET + native decrypt of a ?k=N endpoint. Returns inflated JSON text or null. */
    private suspend fun decryptApiCall(
        url: String,
        referer: String = baseUrl,
        isRetry: Boolean = false,
    ): String? {
        val creds = credentials
        val version = creds.version
        val seed = creds.seed
        val info = creds.info

        val finalUrl = if (url.contains("k=")) {
            url.replace(API_VERSION_REGEX, "$1k=$version")
        } else {
            val sep = if (url.contains("?")) "&" else "?"
            "$url${sep}k=$version"
        }

        var statusCode = -1
        val responseBytes = try {
            val response = client.get(finalUrl, apiHeaders(referer), ensureSuccess = false)
            statusCode = response.code
            response.readBodyBounded(MAX_API_BODY_BYTES)
        } catch (e: Exception) {
            Log.w(TAG, "decryptApiCall request failed: $finalUrl", e)
            null
        }

        if (statusCode == HTTP_UPGRADE_REQUIRED) {
            if (isRetry) return null
            Log.w(TAG, "Site rejected build k=$version with 426 for $finalUrl. Awaiting credential resync...")
            val refreshed = sync.sync(force = true, replaceStored = true)
            if (refreshed != null && refreshed != creds) {
                return decryptApiCall(url, referer, isRetry = true)
            }
            return null
        }

        if (responseBytes != null && statusCode in 200..299) {
            val decrypted = Crypto.decryptInfo(responseBytes, version, seed, info)
            if (decrypted != null) {
                return decrypted
            }
            Log.w(TAG, "decryptInfo failed for $finalUrl with version=$version. Triggering WebView sync...")
            val newCreds = sync.sync(force = true, replaceStored = true)
            if (!isRetry && newCreds != null && newCreds != creds) {
                return decryptApiCall(url, referer, isRetry = true)
            }
        } else {
            Log.w(TAG, "decryptApiCall got no usable body for $finalUrl (status=$statusCode)")
        }

        return null
    }

    // ========================== Popular & Latest ==========================
    private fun titlesRequest(page: Int, sort: String, track: String = ""): Request {
        val url = "$apiUrl/titles".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "28")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", sort)
            .apply { if (track.isNotBlank()) addQueryParameter("track", track) }
            .build()

        val referer = buildString {
            append("$baseUrl/browse?sort=$sort")
            if (track.isNotBlank()) append("&track=$track")
        }
        return GET(url, apiHeaders(referer))
    }

    private fun popularRequest(page: Int): Request = titlesRequest(page, "trending_week")

    private fun latestRequest(page: Int): Request = titlesRequest(page, "latest", latestTrack)

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchTitlesSkippingNsfw(page) { popularRequest(it) }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchTitlesSkippingNsfw(page) { latestRequest(it) }

    // =============================== Search ===============================
    private val filterFetchExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "GotakuFilterFetch").apply { isDaemon = true }
        }
    }
    private val filterFetchQueued = AtomicBoolean(false)

    override fun getFilterList(): AnimeFilterList {
        val filterList = Filters.getFilterList()
        if (Filters.shouldFetch() && filterFetchQueued.compareAndSet(false, true)) {
            filterFetchExecutor.execute {
                try {
                    Filters.fetchAndCacheFilters(client, apiHeaders("$baseUrl/browse"), apiUrl)
                } finally {
                    filterFetchQueued.set(false)
                }
            }
        }
        return filterList
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = mutableListOf<Pair<String, String>>()

        if (query.isNotBlank()) params += "q" to query
        filters.forEach { f ->
            when (f) {
                is Filters.SortFilter -> f.getValue()?.let { params += "sort" to it }
                is Filters.SelectFilter -> f.getValue()?.let { params += f.param to it }
                is Filters.TrackFilter -> f.getValue()?.let { params += "track" to it }
                is Filters.TriStateGroup -> {
                    f.state.forEach { item ->
                        when (item.state) {
                            AnimeFilter.TriState.STATE_INCLUDE -> params += "${f.param}[]" to item.value
                            AnimeFilter.TriState.STATE_EXCLUDE -> params += "${f.param}_exclude[]" to item.value
                            else -> {}
                        }
                    }
                }
                is Filters.TagModeFilter -> f.getValue()?.let { params += "tag_mode" to it }
                else -> {}
            }
        }

        val url = "$apiUrl/titles".toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
            addQueryParameter("limit", "28")
            addQueryParameter("page", page.toString())
        }.build()

        val referer = buildString {
            append("$baseUrl/browse")
            val spaParams = buildList {
                addAll(params.map { (k, v) -> k.removeSuffix("[]") to v })
                if (page > 1) add("page" to page.toString())
            }
            if (spaParams.isNotEmpty()) {
                spaParams.joinTo(this, prefix = "?", separator = "&") { (k, v) ->
                    "$k=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20")
                }
            }
        }
        return GET(url, apiHeaders(referer))
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = fetchTitlesSkippingNsfw(page) { searchRequest(it, query, filters) }

    private suspend fun fetchTitlesSkippingNsfw(
        page: Int,
        requestFn: (Int) -> Request,
    ): AnimesPage {
        if (Filters.shouldFetch()) {
            Filters.fetchAndCacheFilters(client, apiHeaders("$baseUrl/browse"), apiUrl)
        }
        var currentPage = page
        val totalPages = if (hideNsfw) 20 else 1 // cap; or calculate from total

        while (currentPage - page < totalPages) {
            val response = client.newCall(requestFn(currentPage)).awaitSuccess()
            val dto = response.parseAs<TitlesResponseDto>()

            if (!hideNsfw) {
                return AnimesPage(dto.data.map { it.toSAnime(preferRomajiTitles) }, dto.meta?.hasMore ?: false)
            }

            val safeTitles = dto.data.filter { it.isAdult != true }.map { it.toSAnime(preferRomajiTitles) }
            val hasMore = dto.meta?.hasMore ?: false

            if (safeTitles.isNotEmpty() || !hasMore) {
                return AnimesPage(safeTitles, hasMore)
            }

            // All-NSFW page — calculate if more pages exist
            val meta = dto.meta
            val total = meta.total
            val limit = meta.limit
            if (total > 0 && currentPage * limit >= total) {
                return AnimesPage(emptyList(), false) // past the end
            }
            currentPage++
        }
        return AnimesPage(emptyList(), false)
    }

    // =============================== Details ==============================
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/title/${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val details = if (fetchDetails) {
            async {
                fetchDetails(anime.url)
                    ?: throw Exception("Failed to load title details. Try refreshing or check the site in WebView.")
            }
        } else {
            null
        }
        val eps = if (fetchEpisodes) async { fetchEpisodeList(anime) } else null

        val updated = details?.await()?.let { data ->
            data.title.toSAnime(preferRomajiTitles).apply { description = buildDescription(data.title) }
        } ?: anime

        SAnimeUpdate(updated, eps?.await() ?: episodes)
    }

    private suspend fun fetchDetails(slug: String): DetailsDataDto? {
        detailCache.get(slug)?.let { return it }
        return try {
            client.get("$apiUrl/titles/$slug", apiHeaders("$baseUrl/title/$slug"))
                .parseAs<DetailsResponseDto>().data
                .also { detailCache.put(slug, it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildDescription(dto: TitleDetailDto): String = buildString {
        val score = dto.malScore ?: dto.ratingsAvg
        if (score != null && score > 0) {
            val stars = (score / 2.0).roundToInt().coerceIn(1, 5)
            val scoreStr = if (score % 1.0 == 0.0) score.toInt().toString() else score.toString()
            append("★".repeat(stars)).append("☆".repeat(5 - stars)).append(" $scoreStr\n\n")
        }

        dto.synopsis?.let { raw ->
            val cleaned = raw.replace(BR_REGEX, "\n").replace(HTML_TAG_REGEX, "").trim()
            if (cleaned.isNotBlank()) append(cleaned).append("\n\n")
        }

        val infoLines = mutableListOf<String>()

        dto.altNames.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }
            ?.let { infoLines.add("**Alternative Titles**: ${it.joinToString(" • ")}") }

        dto.format?.takeIf { it.isNotBlank() }?.let { infoLines.add("**Format**: $it") }

        val sourceStr = dto.source?.takeIf { it.isNotBlank() }
        val countryStr = dto.country?.takeIf { it.isNotBlank() }
        if (sourceStr != null || countryStr != null) {
            infoLines.add("**Source**: " + listOfNotNull(sourceStr, countryStr).joinToString(" • "))
        }

        when {
            dto.aired != null && dto.ended != null ->
                infoLines.add("**Airing**: From ${dto.aired} to ${dto.ended}")
            dto.aired != null -> infoLines.add("**Start Date**: ${dto.aired}")
            dto.ended != null -> infoLines.add("**End Date**: ${dto.ended}")
        }

        dto.season?.takeIf { it.isNotBlank() }?.let { infoLines.add("**Season**: $it") }
        dto.durationMinutes?.takeIf { it > 0 }?.let { infoLines.add("**Duration**: ${it}m") }
        dto.ageRating?.takeIf { it.isNotBlank() }?.let { infoLines.add("**Age Rating**: $it") }

        val production = (
            dto.studios.mapNotNull { it.name.takeIf(String::isNotBlank) } +
                dto.producers.mapNotNull { it.name.takeIf(String::isNotBlank) }
            )
            .distinct().takeIf { it.isNotEmpty() }
        production?.let { infoLines.add("**Production**: ${it.joinToString(", ")}") }

        if (infoLines.isNotEmpty()) append(infoLines.joinToString("\n")).append("\n")

        if (dto.links.isNotEmpty()) {
            val trackers = dto.links.entries.mapNotNull { (key, url) ->
                url?.takeIf { it.isNotBlank() }?.let { "[${TRACKER_LABELS[key] ?: key.uppercase()}]($it)" }
            }
            if (trackers.isNotEmpty()) append("**Trackers**: ${trackers.joinToString(" • ")}\n")
        }
    }

    // ============================== Related ===============================
    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val data = fetchDetails(anime.url) ?: return emptyList()
        val seen = mutableSetOf(anime.url)

        // Seasons first (same series, different season)
        val seasons = data.seasons.mapNotNull { season ->
            val id = season.id.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            // Prefer full_name ("Cyberpunk: Edgerunners 2") over name ("Season 2")
            val name = season.fullName?.takeIf { it.isNotBlank() }
                ?: season.name?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null // skip current season / duplicates

            SAnime.create().apply {
                url = id
                title = name
                thumbnail_url = season.posterUrl?.takeIf { it.isNotBlank() }
            }
        }

        val byRelation = LinkedHashMap<String, MutableList<SAnime>>()
        for (rel in data.relations) {
            val entry = relatedEntry(rel, seen) ?: continue
            val group = rel.relation?.takeIf(String::isNotBlank) ?: "Related"
            byRelation.getOrPut(group) { mutableListOf() }.add(entry)
        }

        // Site recommendations get their own section
        val recommended = data.recommendations.mapNotNull { relatedEntry(it, seen) }

        return buildList {
            if (seasons.isNotEmpty()) add(Related("Seasons", seasons))
            byRelation.forEach { (label, animes) -> add(Related(label, animes)) }
            if (recommended.isNotEmpty()) add(Related("Recommended", recommended))
        }
    }

    private fun relatedEntry(rel: RelatedTitleDto, seen: MutableSet<String>): SAnime? {
        val relId = rel.id?.takeIf { it.isNotBlank() } ?: return null
        val relTitle = rel.displayTitle(preferRomajiTitles)?.takeIf { it.isNotBlank() } ?: return null
        if (!seen.add(relId)) return null
        return SAnime.create().apply {
            url = relId
            title = relTitle
            thumbnail_url = rel.posterUrl?.takeIf { it.isNotBlank() }
        }
    }

    // ========================= Episodes (encrypted) =======================
    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> {
        val json = decryptApiCall("$apiUrl/titles/${anime.url}/episodes?k=${credentials.version}", "$baseUrl/title/${anime.url}")
            ?: throw Exception("Failed to load or decrypt episode list. Please try refreshing or check the site in WebView.")

        val episodes = try {
            json.parseAs<GotakuEnvelope<List<EpisodeDto>>>().data
        } catch (_: Exception) {
            null
        }?.takeIf { it.isNotEmpty() }
            ?: throw Exception("No episodes found. Check if there are any in WebView.")

        return episodes.mapIndexed { index, ep ->
            SEpisode.create().apply {
                val num = ep.number ?: ep.label?.toDoubleOrNull() ?: (index + 1).toDouble()
                val numStr = if (num % 1.0 == 0.0) num.toInt().toString() else num.toString()

                episode_number = num.toFloat()
                url = "${anime.url}/${ep.id}"
                name = ep.name?.takeIf { it.isNotBlank() }?.let { "Episode $numStr - $it" }
                    ?: "Episode $numStr"

                scanlator = when {
                    ep.sub && ep.dub -> "Sub & Dub"
                    ep.sub -> "Sub"
                    ep.dub -> "Dub"
                    else -> null
                }
                fillermark = ep.isFiller
                preview_url = ep.thumbnailUrl?.takeIf { it.isNotBlank() }
                date_upload = synchronized(dateFormatLock) { dateFormat.tryParse(ep.airedAt) }
            }
        }.reversed()
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val bits = episode.url.split("/", limit = 2)
        val slug = bits.getOrNull(0).orEmpty()
        val epId = bits.getOrNull(1).orEmpty()
        return "$baseUrl/title/$slug?ep=$epId"
    }

    // =================== Hosters (one encrypted fetch) ====================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val bits = episode.url.split("/", limit = 2)
        val slug = bits.getOrNull(0).orEmpty()
        val epId = bits.getOrNull(1).orEmpty()
        if (slug.isEmpty() || epId.isEmpty()) return emptyList()

        val watchReferer = "$baseUrl/title/$slug?ep=$epId"

        val flags = try {
            decryptApiCall("$apiUrl/episodes/$epId?k=${credentials.version}", watchReferer)
                ?.parseAs<GotakuEnvelope<AudioFlagsDto>>()?.data
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val excluded = excludedAudioTypes
        val includeDownloads = showDownloads
        val serversStr = flags.servers.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "1"

        fun hoster(type: String, label: String, isDownload: Boolean = false) = Hoster(
            hosterName = if (isDownload) "$label (Download)" else label,
            internalData = "${if (isDownload) "download" else "embed"}::$slug::$epId::$type::$serversStr",
        )

        return buildList {
            if (flags.softSub) {
                add(hoster("soft_sub", "Soft Sub", isDownload = includeDownloads))
            }
            if (flags.hardSub) {
                add(hoster("hard_sub", "Hard Sub", isDownload = includeDownloads))
            }
            if (flags.dub) {
                add(hoster("dub", "Dub", isDownload = includeDownloads))
            }
        }.filterNot { it.internalData.split("::").getOrNull(3) in excluded }
    }

    // ============================ Hoster Sorting ==========================
    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferredLabel = HOSTER_LABELS[preferredAudio] ?: "Soft Sub"
        val preferredServer = preferredServerType
        val preferredAud = preferredAudio
        return sortedByDescending { h ->
            val isDownload = h.internalData.startsWith("download")
            val matchesServerType = if (preferredServer == "download") isDownload else !isDownload
            val matchesAudio = h.hosterName.startsWith(preferredLabel, ignoreCase = true)

            when {
                matchesAudio && matchesServerType -> 5
                matchesAudio -> 4
                matchesServerType -> 3
                preferredAud != "dub" && h.hosterName.contains("Sub", ignoreCase = true) -> 2
                else -> 1
            }
        }
    }

    private suspend fun fetchEmbedDto(
        epId: String,
        type: String,
        watchReferer: String,
        server: Int? = null,
    ): EmbedDto? {
        val serverParam = if (server != null) "&server=$server" else ""
        val embedJson = decryptApiCall("$apiUrl/episodes/$epId/embed?type=$type$serverParam&k=${credentials.version}", watchReferer)
        return try {
            embedJson?.parseAs<GotakuEnvelope<EmbedDto>>()?.data
        } catch (_: Exception) {
            null
        }
    }

    // ============================== Videos ================================
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split("::")
        if (parts.size < 4) return emptyList()
        val kind = parts[0]
        val slug = parts[1]
        val epId = parts[2]
        val type = parts[3]
        val serverList = parts.getOrNull(4)?.split(",")?.mapNotNull { it.toIntOrNull() }?.takeIf { it.isNotEmpty() } ?: listOf(1)
        val watchReferer = "$baseUrl/title/$slug?ep=$epId"

        return when (kind) {
            "embed" -> {
                val safeServerList = serverList.filter { it in 1..10 }.take(5)
                val hasMultipleServers = safeServerList.size > 1
                val prefServerNum = preferredServer.toIntOrNull() ?: 1
                val sortedServerList = safeServerList.sortedByDescending { it == prefServerNum }

                var videos = emptyList<Video>()
                for (s in sortedServerList) {
                    val serverParam = if (s > 1) s else null
                    val serverPrefix = if (hasMultipleServers) "Server $s" else null
                    val result = runCatching {
                        val embedDto = fetchEmbedDto(epId, type, watchReferer, server = serverParam)
                            ?: return@runCatching emptyList()
                        val embedPath = embedDto.url ?: return@runCatching emptyList()
                        val embedUrl = if (embedPath.startsWith("https")) embedPath else "$baseUrl$embedPath"
                        extractViaHttp(embedUrl, watchReferer, embedDto, serverPrefix)
                    }.getOrElse {
                        Log.w(TAG, "Server $s embed extraction failed", it)
                        emptyList()
                    }

                    if (result.isNotEmpty()) {
                        videos = result
                        break
                    }
                    if (sortedServerList.size > 1) {
                        delay(1000.milliseconds)
                    }
                }

                finalizeVideos(videos, hoster)
            }
            "download" -> extractDownload(epId, type, watchReferer, hoster)
            else -> emptyList()
        }
    }

    private suspend fun extractViaHttp(
        embedUrl: String,
        watchReferer: String,
        embedDto: EmbedDto,
        serverPrefix: String? = null,
    ): List<Video> = try {
        extractViaHttpImpl(embedUrl, watchReferer, embedDto, serverPrefix)
    } catch (e: Exception) {
        Log.w(TAG, "extractViaHttp failed: $embedUrl", e)
        emptyList()
    }

    private data class ManifestAttrs(
        val base: String,
        val stamp: String,
        val captionsBase: String?,
    )

    private fun resolveCaptionsBase(raw: String?, pageUrl: String): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return pageUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()
            ?: trimmed.takeIf { it.startsWith("https://") }
    }

    private fun extractManifestAttrs(html: String, pageUrl: String): ManifestAttrs? {
        val doc = Jsoup.parseBodyFragment(html, pageUrl)
        val element = doc.selectFirst("[data-manifest-base][data-manifest-stamp]")
        if (element != null) {
            val base = element.attr("data-manifest-base").trim()
            val stamp = element.attr("data-manifest-stamp").trim()
            val captionsBase = resolveCaptionsBase(element.attr("data-captions-base"), pageUrl)
            if (base.startsWith("https://") && stamp.isNotEmpty()) {
                return ManifestAttrs(base, stamp, captionsBase)
            }
        }
        val forwardMatch = MANIFEST_ATTRS_REGEX.find(html)
        if (forwardMatch != null) {
            val (base, stamp) = forwardMatch.destructured
            val rawCaptionsBase = CAPTIONS_BASE_REGEX.find(html)?.groupValues?.get(1)
            val captionsBase = resolveCaptionsBase(rawCaptionsBase, pageUrl)
            if (base.startsWith("https://") && stamp.isNotEmpty()) {
                return ManifestAttrs(base, stamp, captionsBase)
            }
        }
        val reverseMatch = MANIFEST_ATTRS_REVERSE_REGEX.find(html)
        if (reverseMatch != null) {
            val stamp = reverseMatch.groupValues[1]
            val base = reverseMatch.groupValues[2]
            val rawCaptionsBase = CAPTIONS_BASE_REGEX.find(html)?.groupValues?.get(1)
            val captionsBase = resolveCaptionsBase(rawCaptionsBase, pageUrl)
            if (base.startsWith("https://") && stamp.isNotEmpty()) {
                return ManifestAttrs(base, stamp, captionsBase)
            }
        }
        return null
    }

    private suspend fun extractViaHttpImpl(
        embedUrl: String,
        watchReferer: String,
        embedDto: EmbedDto,
        serverPrefix: String? = null,
    ): List<Video> {
        val html = client.get(embedUrl, apiHeaders(watchReferer))
            .readBodyBoundedString(MAX_HTML_BODY_BYTES) ?: return emptyList()

        val attrs = extractManifestAttrs(html, embedUrl) ?: return emptyList()
        val base = attrs.base
        val stamp = attrs.stamp

        // Handshake: the nonce salts the response key, so the same
        // object must build the request and decrypt the response.
        val handshake = Crypto.ManifestHandshake(base, stamp)
        val requestPath = handshake.requestPath() ?: return emptyList()

        val manifestHeaders = apiHeaders(embedUrl).newBuilder()
            .set("Accept", "text/plain")
            .build()
        val encBody = client.get("$base/$requestPath", manifestHeaders)
            .readBodyBoundedString(MAX_HTML_BODY_BYTES) ?: return emptyList()
        val manifest = try {
            handshake.decryptResponse(encBody)?.parseAs<ManifestDto>()
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val streamUrl = manifest.source?.takeIf { it.isNotBlank() } ?: return emptyList()
        val keySeed = manifest.keySeed.orEmpty()
        val segmentBytes = manifest.obf?.segmentBytes ?: 0 // 0 => passthrough

        val manifestUrl = streamUrl.toHttpUrlOrNull() ?: return emptyList()
        val cdnHosts = manifest.hosts + manifest.fallbacks
        gotakuStream.registerStream(manifestUrl, keySeed, segmentBytes, cdnHosts = cdnHosts)
        val playlistBody = client.get(streamUrl, headers).bodyString()
        if (!playlistBody.contains("#EXTM3U")) return emptyList()

        val thumbsUrl = manifest.thumbnails?.takeIf { it.isNotBlank() }

        val embedId = EMBED_ID_REGEX.find(html)?.groupValues?.get(1) ?: extractEmbedId(embedUrl)
        val capBase = attrs.captionsBase
            ?: embedId?.let { id ->
                embedUrl.toHttpUrlOrNull()?.let { u -> "${u.scheme}://${u.host}/embed/$id/captions" }
            }
            ?: embedUrl.takeIf { it.contains("/embed/") }?.substringBefore("?")?.removeSuffix("/")?.let { "$it/captions" }
        val subtitleTracks = manifest.subtitles.orEmpty().mapNotNull { s ->
            val langCode = s.lang ?: s.language
            val genUrl = generatedCaptionUrl(capBase, handshake, langCode)
            val rawSubUrl = s.src ?: s.url ?: s.file ?: genUrl
            rawSubUrl?.takeIf { it.isNotBlank() }?.let { url ->
                val resolvedUrl = embedUrl.toHttpUrlOrNull()?.resolve(url)?.toString() ?: url
                if (s.src != null) {
                    gotakuStream.registerCaptions(
                        listOf(resolvedUrl),
                        keySeed = keySeed,
                        segmentBytes = segmentBytes,
                        cdnHosts = cdnHosts,
                        referer = embedUrl,
                    )
                } else {
                    gotakuStream.registerCaptions(
                        listOf(resolvedUrl),
                        nonce = handshake.nonce,
                        cdnHosts = cdnHosts,
                        referer = embedUrl,
                    )
                }
                Track(resolvedUrl, s.label ?: s.name ?: s.language ?: s.lang ?: "Unknown")
            }
        }

        val timestamps = buildList {
            embedDto.skip?.let { skip ->
                skip.intro
                    ?.takeIf { it.size >= 2 && it[1] > it[0] }
                    ?.let { add(TimeStamp(it[0], it[1], name = "Intro", type = ChapterType.Opening)) }
                skip.outro
                    ?.takeIf { it.size >= 2 && it[1] > it[0] }
                    ?.let { add(TimeStamp(it[0], it[1], name = "Outro", type = ChapterType.Ending)) }
            }
        }

        val videos = playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            referer = baseUrl,
            masterHeaders = headers,
            videoHeaders = headers,
            videoNameGen = { quality ->
                if (!serverPrefix.isNullOrBlank()) "$serverPrefix - $quality" else quality
            },
            subtitleList = subtitleTracks,
        ).map { v ->
            (if (timestamps.isNotEmpty()) v.copy(timestamps = timestamps) else v)
                .copy(internalData = thumbsUrl?.let { THUMBNAILS_PREFIX + it } ?: v.internalData)
        }

        return videos
    }

    private suspend fun extractDownload(
        epId: String,
        type: String,
        watchReferer: String,
        hoster: Hoster,
    ): List<Video> {
        val parts = hoster.internalData.split("::")
        val serverList = parts.getOrNull(4)?.split(",")?.mapNotNull { it.toIntOrNull() }?.takeIf { it.isNotEmpty() } ?: listOf(1)
        val safeServerList = serverList.filter { it in 1..10 }.take(5)
        val hasMultipleServers = safeServerList.size > 1
        val prefServerNum = preferredServer.toIntOrNull() ?: 1
        val sortedServerList = safeServerList.sortedByDescending { it == prefServerNum }

        var videos = emptyList<Video>()
        for (s in sortedServerList) {
            val serverParam = if (s > 1) s else null
            val serverPrefix = if (hasMultipleServers) "Server $s" else null
            val result = runCatching {
                extractDownloadImpl(epId, type, watchReferer, serverParam, serverPrefix)
            }.getOrElse {
                Log.w(TAG, "Server $s download extraction failed", it)
                emptyList()
            }

            if (result.isNotEmpty()) {
                videos = result
                break
            }
            if (sortedServerList.size > 1) {
                delay(1000.milliseconds)
            }
        }

        return finalizeVideos(videos, hoster)
    }

    private suspend fun extractDownloadImpl(
        epId: String,
        type: String,
        watchReferer: String,
        server: Int? = null,
        serverPrefix: String? = null,
    ): List<Video> {
        val serverParam = if (server != null) "&server=$server" else ""
        // 1. Fetch the embed URL (same encrypted endpoint as streaming)
        val embedJson = decryptApiCall("$apiUrl/episodes/$epId/embed?type=$type$serverParam&k=${credentials.version}", watchReferer)
        val embedDto = try {
            embedJson?.parseAs<GotakuEnvelope<EmbedDto>>()?.data
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val embedPath = embedDto.url ?: return emptyList()
        val embedUrl = if (embedPath.startsWith("https")) embedPath else "$baseUrl$embedPath"

        // 2. Fetch the embed page HTML to scrape data-download-url and embed attrs
        val embedHtml = client.get(embedUrl, apiHeaders(watchReferer))
            .readBodyBoundedString(MAX_HTML_BODY_BYTES) ?: return emptyList()
        val embedAttrs = extractManifestAttrs(embedHtml, embedUrl)
        val downloadUrl = DOWNLOAD_URL_REGEX.find(embedHtml)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("https://") } ?: return emptyList()

        // 3. Fetch the download page (follows redirect to gotakudl.top)
        val downloadResponse = client.get(downloadUrl, apiHeaders(embedUrl))
        val finalDownloadUrl = downloadResponse.request.url.toString()
        val downloadHtml = downloadResponse
            .readBodyBoundedString(MAX_HTML_BODY_BYTES) ?: return emptyList()

        // 4. Verify the source-types list includes our audio type
        val sourceTypes = SOURCE_TYPE_REGEX.findAll(downloadHtml)
            .map { it.groupValues[1].trim() }.toList()
        val typeLabels = mapOf("soft_sub" to "Soft sub", "hard_sub" to "Hard sub", "dub" to "Dub")
        val expectedLabel = typeLabels[type]
        if (expectedLabel != null && sourceTypes.isNotEmpty() && expectedLabel !in sourceTypes) {
            return emptyList() // download page doesn't offer this audio type
        }

        // 5. Scrape manifest attrs + quality options
        val attrs = extractManifestAttrs(downloadHtml, finalDownloadUrl) ?: return emptyList()
        val dlBase = attrs.base
        val dlStamp = attrs.stamp
        val qualitiesByHeight = parseDownloadQualities(downloadHtml).associateBy { it.height }

        // 6. Handshake + manifest fetch
        val handshake = Crypto.ManifestHandshake(dlBase, dlStamp)
        val requestPath = handshake.requestPath() ?: return emptyList()
        val manifestHeaders = apiHeaders(finalDownloadUrl).newBuilder()
            .set("Accept", "text/plain")
            .build()
        val encBody = client.get("$dlBase/$requestPath", manifestHeaders)
            .readBodyBoundedString(MAX_HTML_BODY_BYTES) ?: return emptyList()
        val manifest = try {
            handshake.decryptResponse(encBody)?.parseAs<ManifestDto>()
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val streamUrl = manifest.source?.takeIf { it.isNotBlank() } ?: return emptyList()
        val keySeed = manifest.keySeed.orEmpty()
        val segmentBytes = manifest.obf?.segmentBytes ?: 0

        // 7. Register the download manifest: its requests need the CDN root as Referer/Origin
        val downloadReferer = dlBase.toHttpUrl().let { "${it.scheme}://${it.host}/" }
        val manifestUrl = streamUrl.toHttpUrlOrNull() ?: return emptyList()
        val cdnHosts = manifest.hosts + manifest.fallbacks
        gotakuStream.registerStream(manifestUrl, keySeed, segmentBytes, cdnHosts = cdnHosts, referer = downloadReferer)
        val playlistBody = client.get(streamUrl, headers).bodyString()
        if (!playlistBody.contains("#EXTM3U")) return emptyList()

        val thumbsUrl = manifest.thumbnails?.takeIf { it.isNotBlank() }

        val downloadEmbedId = EMBED_ID_REGEX.find(downloadHtml)?.groupValues?.get(1) ?: extractEmbedId(embedUrl)
        val capBase = embedAttrs?.captionsBase
            ?: attrs.captionsBase
            ?: downloadEmbedId?.let { id ->
                finalDownloadUrl.toHttpUrlOrNull()?.let { u -> "${u.scheme}://${u.host}/embed/$id/captions" }
            }
            ?: finalDownloadUrl.takeIf { it.contains("/embed/") || it.contains("/download/") }
                ?.substringBefore("?")?.removeSuffix("/")?.let { "$it/captions" }
        val subtitleTracks = manifest.subtitles.orEmpty().mapNotNull { s ->
            val langCode = s.lang ?: s.language
            val genUrl = generatedCaptionUrl(capBase, handshake, langCode)
            val rawSubUrl = s.src ?: s.url ?: s.file ?: genUrl
            rawSubUrl?.takeIf { it.isNotBlank() }?.let { url ->
                val resolvedUrl = finalDownloadUrl.toHttpUrlOrNull()?.resolve(url)?.toString() ?: url
                if (s.src != null) {
                    gotakuStream.registerCaptions(
                        listOf(resolvedUrl),
                        keySeed = keySeed,
                        segmentBytes = segmentBytes,
                        cdnHosts = cdnHosts,
                        referer = downloadReferer,
                    )
                } else {
                    gotakuStream.registerCaptions(
                        listOf(resolvedUrl),
                        nonce = handshake.nonce,
                        cdnHosts = cdnHosts,
                        referer = downloadReferer,
                    )
                }
                Track(resolvedUrl, s.label ?: s.name ?: s.language ?: s.lang ?: "Unknown")
            }
        }

        // 8. Extract HLS variants, labeling each with its file size
        val videos = playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            referer = baseUrl,
            masterHeaders = headers,
            videoHeaders = headers,
            videoNameGen = { qualityLabel ->
                val height = QUALITY_REGEX.find(qualityLabel)?.groupValues?.get(1)?.toIntOrNull()
                val quality = height?.let { qualitiesByHeight[it] }
                val label = if (quality != null) {
                    "$qualityLabel • ${formatFileSize(quality.size)}"
                } else {
                    qualityLabel
                }
                if (!serverPrefix.isNullOrBlank()) "$serverPrefix - $label" else label
            },
            subtitleList = subtitleTracks,
        ).map { v -> v.copy(internalData = thumbsUrl?.let { THUMBNAILS_PREFIX + it } ?: v.internalData) }

        return videos
    }

    private fun finalizeVideos(videos: List<Video>, hoster: Hoster): List<Video> {
        if (videos.isEmpty()) return emptyList()

        val preferredLabel = HOSTER_LABELS[preferredAudio] ?: "Soft Sub"
        val isDownloadHoster = hoster.internalData.startsWith("download")
        val matchesServerType = if (preferredServerType == "download") isDownloadHoster else !isDownloadHoster
        val hosterMatches = hoster.hosterName.startsWith(preferredLabel, ignoreCase = true) && matchesServerType

        val prefServerPrefix = "Server $preferredServer"
        val preferredVideo = videos.firstOrNull { it.videoTitle.startsWith(prefServerPrefix) && it.videoTitle.substringBefore("•").contains(preferredQuality) }
            ?: videos.firstOrNull { it.videoTitle.startsWith(prefServerPrefix) }
            ?: videos.firstOrNull { it.videoTitle.substringBefore("•").contains(preferredQuality) }
            ?: videos.firstOrNull()

        return videos
            .sortedByDescending { it === preferredVideo }
            .map { v ->
                if (v === preferredVideo && hosterMatches) v.copy(preferred = true) else v
            }
    }

    private data class DownloadQuality(val height: Int, val fileName: String, val size: Long)

    private fun parseDownloadQualities(html: String): List<DownloadQuality> {
        val valueRegex = Regex("""value="(\d+)"""")
        val fileNameRegex = Regex("""data-file-name="([^"]*)"""")
        val sizeRegex = Regex("""data-size="(\d+)"""")
        return QUALITY_INPUT_REGEX.findAll(html).mapNotNull { match ->
            val input = match.value
            val height = valueRegex.find(input)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val fileName = fileNameRegex.find(input)?.groupValues?.get(1).orEmpty()
            val size = sizeRegex.find(input)?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
            DownloadQuality(height, fileName, size)
        }.toList()
    }

    private fun formatFileSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return when {
            mb >= 1024 -> "%.2f GB".format(mb / 1024)
            mb >= 10 -> "${mb.toInt()} MB"
            else -> "%.1f MB".format(mb)
        }
    }

    private fun extractEmbedId(url: String): String? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val segments = httpUrl.pathSegments
        val embedIndex = segments.indexOf("embed")
        if (embedIndex >= 0 && embedIndex + 1 < segments.size) {
            return segments[embedIndex + 1]
        }
        val downloadIndex = segments.indexOf("download")
        if (downloadIndex >= 0 && downloadIndex + 1 < segments.size) {
            return segments[downloadIndex + 1]
        }
        return segments.firstOrNull { it.all { ch -> ch.isDigit() } } ?: segments.getOrNull(1)
    }

    /** Generated captions url — needs both the captions base and the entry's lang. */
    private fun generatedCaptionUrl(capBase: String?, handshake: Crypto.ManifestHandshake, lang: String?): String? {
        val base = capBase ?: return null
        val code = lang ?: return null
        return handshake.requestPath()?.let { "$base/$it/$code" }
    }

    // ============================ Seek previews ===========================
    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return null
        val vttUrl = internal.removePrefix(THUMBNAILS_PREFIX).toHttpUrlOrNull() ?: return null
        // Response overload: sprite urls resolve against the FINAL url if the CDN redirects.
        return VideoThumbnails.fromVtt(client.get(vttUrl, headers))
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LATEST_TRACK_KEY,
            title = "Preferred Type For Latest",
            entries = listOf("All", "Sub", "Dub"),
            entryValues = listOf("", "sub", "dub"),
            default = PREF_LATEST_TRACK_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TITLE_LANG_KEY,
            title = "Preferred Title Language",
            entries = listOf("English", "Romaji"),
            entryValues = listOf("english", "romaji"),
            default = PREF_TITLE_LANG_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = listOf("1080p", "720p", "360p"),
            entryValues = listOf("1080", "720", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            entries = listOf("Server 1", "Server 2"),
            entryValues = listOf("1", "2"),
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred Audio Type",
            entries = listOf("Soft Sub", "Hard Sub", "Dub"),
            entryValues = listOf("soft_sub", "hard_sub", "dub"),
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_AUDIO_EXCLUDE_KEY,
            title = "Exclude Audio Types",
            entries = arrayOf("Soft Sub", "Hard Sub", "Dub").toList(),
            entryValues = arrayOf("soft_sub", "hard_sub", "dub").toList(),
            summary = "Hide hosters of the selected audio types.",
            default = emptySet(),
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_DOWNLOADS_KEY,
            title = "Use Download Servers",
            summary = "Show download servers instead of default streaming servers.",
            default = PREF_SHOW_DOWNLOADS_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_HIDE_NSFW_KEY,
            title = "Hide NSFW Entries",
            summary = "Filter out NSFW titles from browse and search results.",
            default = PREF_HIDE_NSFW_DEFAULT,
        )
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "1"

        private const val PREF_AUDIO_KEY = "preferred_audio"
        private const val PREF_AUDIO_DEFAULT = "soft_sub"

        private const val PREF_LATEST_TRACK_KEY = "preferred_latest_track"
        private const val PREF_LATEST_TRACK_DEFAULT = ""

        private const val PREF_TITLE_LANG_KEY = "preferred_title_language"
        private const val PREF_TITLE_LANG_DEFAULT = "english"
        private const val PREF_TITLE_LANG_ROMAJI = "romaji"

        private const val PREF_AUDIO_EXCLUDE_KEY = "excluded_audio_types"

        private const val PREF_SHOW_DOWNLOADS_KEY = "show_downloads"
        private const val PREF_SHOW_DOWNLOADS_DEFAULT = false

        private const val PREF_HIDE_NSFW_KEY = "hide_nsfw"
        private const val PREF_HIDE_NSFW_DEFAULT = true

        private val HOSTER_LABELS = mapOf(
            "soft_sub" to "Soft Sub",
            "hard_sub" to "Hard Sub",
            "dub" to "Dub",
        )
        private val TRACKER_LABELS = mapOf(
            "al" to "AniList", "mal" to "MyAnimeList", "kitsu" to "Kitsu",
            "anidb" to "AniDB", "ap" to "Anime-Planet", "ann" to "ANN",
            "anisearch" to "Anisearch", "simkl" to "Simkl",
            "tmdb" to "TMDB", "tvdb" to "TVDB", "imdb" to "IMDB",
        )

        private const val MAX_API_BODY_BYTES = 8 * 1024 * 1024

        private const val HTTP_UPGRADE_REQUIRED = 426

        private const val CREDENTIAL_REFRESH_INTERVAL_MS = 30L * 60 * 1000

        private const val TAG = "Gotaku"

        private const val THUMBNAILS_PREFIX = "gotaku_thumbs::"

        /**
         * Release of a dropped instance's refresh loop — companion (static)
         * on purpose: the scheduled tick must not touch instance members,
         * otherwise the task pins the source [Gotaku] forever and the
         * WeakReference release signal can never fire.
         */
        private fun releaseCredentialLoop(
            futureRef: AtomicReference<ScheduledFuture<*>?>,
            executor: ScheduledExecutorService,
        ) {
            futureRef.get()?.cancel(false)
            executor.shutdownNow()
            Log.d(TAG, "Credential refresh loop released (source instance dropped by host)")
        }

        private const val MAX_HTML_BODY_BYTES = 2 * 1024 * 1024

        private val API_VERSION_REGEX = Regex("""([?&])k=\d+""")

        private val SOURCE_TYPE_REGEX = Regex("""<li class="source-type">([^<]+)</li>""")
        private val DOWNLOAD_URL_REGEX = Regex("""data-download-url="([^"]+)"""")
        private val QUALITY_INPUT_REGEX = Regex("""<input\s+[^>]*name="quality"[^>]*>""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})""")
        private val MANIFEST_ATTRS_REGEX =
            Regex("""data-manifest-base=["']([^"']+)["'][^>]*data-manifest-stamp=["']([^"']+)["']""")
        private val MANIFEST_ATTRS_REVERSE_REGEX =
            Regex("""data-manifest-stamp=["']([^"']+)["'][^>]*data-manifest-base=["']([^"']+)["']""")
        private val CAPTIONS_BASE_REGEX =
            Regex("""data-captions-base=["']([^"']+)["']""")
        private val EMBED_ID_REGEX =
            Regex("""(?:data-(?:embed-)?id=["']?|id["']?\s*:\s*["']?|/embed/)([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("""</?(i|b|em)>""", RegexOption.IGNORE_CASE)
    }
}
