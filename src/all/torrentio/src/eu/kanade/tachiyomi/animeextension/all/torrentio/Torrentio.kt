package eu.kanade.tachiyomi.animeextension.all.torrentio

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.AioMeta
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.AioMetaDetail
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.AioMetaDetailResponse
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.CatalogResponse
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.EpisodeVideo
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.SegmentsDto
import eu.kanade.tachiyomi.animeextension.all.torrentio.dto.StreamDataTorrent
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeSeasonUpdate
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

@Source
abstract class Torrentio :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = false

    private val preferences by getPreferencesLazy()

    override fun getAnimeUrl(anime: SAnime): String {
        val id = anime.url.substringBefore(",")
        return if (id.startsWith("tt")) "https://www.imdb.com/title/$id/" else baseUrl
    }

    private val aioMetadataUrl = "https://aiometadata.elfhosted.com/stremio/f616d98a-3d3a-4c97-a68e-d970ee0c92ab"
    private val streamingCatalogUrl = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club"
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    // ============================== Popular ================================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val (movieResults, seriesResults) = listOf("movie", "series").parallelMap { type ->
            runCatchingCancellable {
                client.get("$streamingCatalogUrl/catalog/$type/$DEFAULT_STREAMING_SERVICE.json")
                    .parseAs<CatalogResponse>().metas.orEmpty()
            }.getOrDefault(emptyList())
        }

        return catalogPage(movieResults, seriesResults, false)
    }

    private fun catalogPage(movieResults: List<AioMeta>, seriesResults: List<AioMeta>, hasNextPage: Boolean): AnimesPage {
        val combined = mutableListOf<AioMeta>()
        val maxSize = maxOf(movieResults.size, seriesResults.size)
        for (i in 0 until maxSize) {
            if (i < movieResults.size) combined.add(movieResults[i])
            if (i < seriesResults.size) combined.add(seriesResults[i])
        }

        return AnimesPage(combined.distinctBy { it.id }.map { it.toSAnime() }, hasNextPage)
    }

    // =============================== Latest / Trending =====================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val skip = (page - 1) * TRENDING_PAGE_SIZE
        val path = if (skip > 0) "tvdb.trending/skip=$skip.json" else "tvdb.trending.json"
        val (seriesResults, movieResults) = listOf("series", "movie").parallelMap { type ->
            runCatchingCancellable {
                client.get("$aioMetadataUrl/catalog/$type/$path")
                    .parseAs<CatalogResponse>().metas.orEmpty()
            }.getOrDefault(emptyList())
        }

        val hasNextPage = seriesResults.size == TRENDING_PAGE_SIZE || movieResults.size == TRENDING_PAGE_SIZE
        return catalogPage(movieResults, seriesResults, hasNextPage)
    }

    // =============================== Search =================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1) ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val imdbId = query.removePrefix(PREFIX_SEARCH)
            val meta = fetchMeta("$imdbId,movie") ?: return AnimesPage(emptyList(), false)
            val resolvedType = meta.type?.lowercase() ?: "movie"

            val anime = catalogEntry(imdbId, resolvedType)
            return AnimesPage(listOf(applyDetails(anime, meta)), false)
        }

        val types = CatalogFilters.mediaType(filters)
        val streamingService = CatalogFilters.streamingService(filters)
        val trimmedQuery = query.trim()

        return coroutineScope {
            val deferredResults = types.map { type ->
                async(Dispatchers.IO) {
                    runCatchingCancellable {
                        val url = if (trimmedQuery.isBlank()) {
                            "$streamingCatalogUrl/catalog/$type/$streamingService.json"
                        } else {
                            aioMetadataUrl.toHttpUrl().newBuilder()
                                .addPathSegment("catalog")
                                .addPathSegment(type)
                                .addPathSegment("search.$type")
                                .addPathSegment("search=$trimmedQuery.json")
                                .build()
                                .toString()
                        }
                        client.get(url).parseAs<CatalogResponse>().metas.orEmpty()
                    }.getOrDefault(emptyList())
                }
            }

            val combined = deferredResults.awaitAll().flatten().distinctBy { it.id }
            AnimesPage(combined.map { it.toSAnime() }, false)
        }
    }

    // =============================== Filters ================================

    override fun getFilterList(): AnimeFilterList = CatalogFilters.getFilterList()

    // ====================== Details & Episodes ==============================

    private suspend fun fetchMeta(animeUrl: String): AioMetaDetail? {
        val parts = animeUrl.split(",")
        val id = parts[0]
        val type = parts.getOrNull(1)?.lowercase()?.ifBlank { "movie" } ?: "movie"

        val types = if (type == "series") listOf("series", "movie") else listOf("movie", "series")
        for (t in types) {
            val meta = runCatchingCancellable {
                client.get("$aioMetadataUrl/meta/$t/$id.json")
                    .parseAs<AioMetaDetailResponse>().meta
            }.getOrNull()
            if (meta != null) return meta
        }
        return null
    }

    override suspend fun fetchAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        val meta = if (fetchDetails || fetchSeasons) fetchMeta(anime.url) else null
        val updatedSeasons = if (fetchSeasons && meta != null) {
            meta.visibleVideos()
                .map { (video, _) -> video.season ?: 1 }
                .distinct()
                .sortedDescending()
                .map { number ->
                    val season = SAnime.create().apply {
                        url = "${anime.url.substringBefore(',')},series,$number"
                        season_number = number.toDouble()
                        fetch_type = FetchType.Episodes
                    }
                    applyDetails(season, meta, number)
                }
                .toList()
        } else {
            seasons
        }
        return SAnimeSeasonUpdate(if (fetchDetails) applyDetails(anime, meta) else anime, updatedSeasons)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val meta = if (fetchDetails || fetchEpisodes) fetchMeta(anime.url) else null
        val season = anime.url.substringAfterLast(',').toIntOrNull()
        val updatedAnime = if (fetchDetails) applyDetails(anime, meta, season) else anime
        val showTitle = meta?.name?.trim()
        if (fetchDetails && season != null && season > 0 && !showTitle.isNullOrEmpty()) {
            updatedAnime.title = "$showTitle Season $season"
        }
        val updatedEpisodes = if (fetchEpisodes) buildEpisodes(meta, season) else episodes
        return SAnimeUpdate(anime = updatedAnime, episodes = updatedEpisodes)
    }

    private fun applyDetails(anime: SAnime, meta: AioMetaDetail?, season: Int? = null): SAnime {
        if (meta == null) return anime

        if (season != null) {
            anime.title = if (season == 0) "Specials" else "Season $season"
        } else {
            meta.name?.let { anime.title = it }
        }
        val poster = season?.let { meta.appExtras?.seasonPosters?.get(it.toString()) }
        (poster?.takeIf { it.isNotBlank() } ?: meta.poster)?.takeIf { it.isNotBlank() }?.let { anime.thumbnail_url = it }
        meta.background?.takeIf { it.isNotBlank() }?.let { anime.background_url = it }
        meta.description?.takeIf { it.isNotBlank() }?.let { anime.description = it.trim() }
        (meta.genres ?: meta.genre)?.takeIf { it.isNotEmpty() }?.let { anime.genre = it.joinToString() }
        (meta.writer ?: meta.director)?.takeIf { it.isNotEmpty() }?.let { anime.author = it.joinToString() }
        (meta.appExtras?.cast?.mapNotNull { it.name }?.take(4) ?: meta.cast?.take(4))
            ?.takeIf { it.isNotEmpty() }?.let { anime.artist = it.joinToString() }
        anime.status = when (meta.status?.trim()?.lowercase()) {
            "continuing" -> SAnime.ONGOING
            "ended" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        return anime
    }

    private fun parseReleaseTime(raw: String?): Long {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return 0L
        return DATE_FORMATTER.tryParse(value).takeIf { it != 0L }
            ?: SIMPLE_DATE_FORMATTER.tryParse(value)
    }

    private fun AioMetaDetail.seasonVideos(): Sequence<EpisodeVideo> {
        val showSeasonZero = preferences.getBoolean(SHOW_SEASON_ZERO_KEY, SHOW_SEASON_ZERO_DEFAULT)
        return videos.orEmpty().asSequence()
            .filter { video -> showSeasonZero || (video.season ?: 1) > 0 }
    }

    private fun AioMetaDetail.visibleVideos(): Sequence<Pair<EpisodeVideo, Long>> {
        val showUpcoming = preferences.getBoolean(UPCOMING_EP_KEY, UPCOMING_EP_DEFAULT)
        val now = System.currentTimeMillis()
        return seasonVideos()
            .map { video -> video to parseReleaseTime(video.firstAired ?: video.released) }
            .filter { (_, releaseTime) -> showUpcoming || releaseTime in 1L..now }
    }

    private fun buildEpisodes(meta: AioMetaDetail?, selectedSeason: Int?): List<SEpisode> {
        if (meta == null) return emptyList()

        return when (meta.type) {
            "series" -> {
                meta.visibleVideos()
                    .filter { (video, _) -> selectedSeason == null || (video.season ?: 1) == selectedSeason }
                    .sortedWith(
                        compareByDescending<Pair<EpisodeVideo, Long>> { it.first.season ?: 1 }
                            .thenByDescending { it.first.number ?: it.first.episode ?: 0 },
                    )
                    .map { (video, releaseTime) ->
                        val number = video.number ?: video.episode ?: 0

                        SEpisode.create().apply {
                            episode_number = number.toFloat()
                            url = "/stream/series/${video.id}.json"
                            date_upload = releaseTime

                            name = buildString {
                                // Entries saved before seasons were split list every season together
                                if (selectedSeason == null) append("S${video.season ?: 1}:")
                                append("E$number")
                                (video.name ?: video.title)
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let {
                                        append(" - ")
                                        append(it)
                                    }
                            }

                            summary = video.overview ?: video.description ?: ""
                            preview_url = video.thumbnail
                        }
                    }
                    .toList()
            }

            "movie" -> listOf(
                SEpisode.create().apply {
                    episode_number = 1f
                    url = "/stream/movie/${meta.id}.json"
                    name = "Complete Movie"
                    date_upload = parseReleaseTime(meta.released)
                },
            )

            else -> emptyList()
        }
    }

    // ============================== Hosters ==================================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = coroutineScope {
        val timestampsDeferred = async(Dispatchers.IO) {
            fetchTimestamps(episode.url)
        }

        val streamsDeferred = async(Dispatchers.IO) {
            runCatchingCancellable {
                val url = buildUrl(episode.url)
                client.get(url).parseAs<StreamDataTorrent>()
            }.getOrNull()
        }

        val streams = streamsDeferred.await()?.streams.orEmpty()
        if (streams.isEmpty()) {
            timestampsDeferred.cancel()
            return@coroutineScope emptyList()
        }

        val timestamps = timestampsDeferred.await()

        val debridProvider = preferences.getString(PREF_DEBRID_KEY, "none")
        val trackers = if (debridProvider == "none") buildTrackerList() else emptyList()

        streams
            .groupBy { getProviderName(it.title, it.name) }
            .mapNotNull outer@{ (provider, providerStreams) ->
                val videoList = providerStreams.mapNotNull { stream ->
                    val urlOrHash = if (debridProvider == "none") {
                        buildString {
                            append("magnet:?xt=urn:btih:${stream.infoHash}")
                            append("&dn=${stream.infoHash}")
                            trackers.forEach { append("&tr=$it") }
                            stream.fileIdx?.let { append("&index=$it") }
                        }
                    } else {
                        stream.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    }

                    Video(
                        videoUrl = urlOrHash,
                        videoTitle = (stream.name?.removePrefix("Torrentio\n") ?: "") + "\n" + (stream.title ?: ""),
                        timestamps = timestamps,
                    )
                }

                if (videoList.isEmpty()) return@outer null

                Hoster(
                    hosterName = PROVIDER_DISPLAY_NAMES[provider] ?: provider.replaceFirstChar { it.uppercase() },
                    videoList = videoList,
                )
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    private fun buildUrl(streamPath: String): String {
        val configSegments = mutableListOf<String>()

        val addConfigParam: (String, Set<String>?) -> Unit = { key, values ->
            values?.filter(String::isNotBlank)?.takeIf { it.isNotEmpty() }?.let {
                configSegments += "$key=${it.joinToString(",")}"
            }
        }

        addConfigParam("providers", preferences.getStringSet(PREF_PROVIDER_KEY, PREF_PROVIDERS_DEFAULT))
        addConfigParam("language", preferences.getStringSet(PREF_LANG_KEY, PREF_LANG_DEFAULT))
        addConfigParam("qualityfilter", preferences.getStringSet(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT))

        val sortKey = preferences.getString(PREF_SORT_KEY, "quality")
        addConfigParam("sort", sortKey?.let { setOf(it) })

        val token = preferences.getString(PREF_TOKEN_KEY, null)
        val debridProvider = preferences.getString(PREF_DEBRID_KEY, "none")

        when {
            token.isNullOrBlank() && debridProvider != "none" -> {
                handler.post {
                    Toast.makeText(
                        applicationContext,
                        "Kindly input the debrid token in the extension settings.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                throw UnsupportedOperationException()
            }

            !token.isNullOrBlank() && debridProvider != "none" -> configSegments += "$debridProvider=$token"
        }

        val configString = configSegments.joinToString("|")
        val formattedPath = streamPath.removePrefix("/")

        return buildString {
            append(baseUrl)
            append("/")
            if (configString.isNotEmpty()) {
                append(configString)
                append("/")
            }
            append(formattedPath)
        }
    }

    fun getProviderName(title: String?, name: String?): String {
        val titleLower = title.orEmpty().lowercase()
        val nameLower = name.orEmpty().lowercase()

        for (provider in PROVIDER_DISPLAY_NAMES.keys) {
            if (titleLower.contains(provider) || nameLower.contains(provider)) return provider
        }

        val titleParts = title.orEmpty().split(BRACKET_REGEX)
        for (part in titleParts) {
            val cleanPart = part.trim().lowercase()
            for (provider in PROVIDER_DISPLAY_NAMES.keys) {
                if (cleanPart.contains(provider)) return provider
            }
        }

        return "unknown"
    }

    suspend fun buildTrackerList(): List<String> = runCatchingCancellable { fetchTrackers().split("\n") }.getOrDefault(emptyList())

    suspend fun fetchTrackers(): String = client.get("https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt")
        .bodyString()
        .trim()

    // ============================ Timestamps ================================

    private suspend fun fetchTimestamps(streamPath: String): List<TimeStamp> = withTimeoutOrNull(TIMESTAMPS_TIMEOUT_MS.milliseconds) { requestTimestamps(streamPath) }
        ?: emptyList()

    private suspend fun requestTimestamps(streamPath: String): List<TimeStamp> = runCatchingCancellable {
        val match = STREAM_PATH_REGEX.find(streamPath) ?: return@runCatchingCancellable emptyList()
        val (type, imdbId, season, episode) = match.destructured
        val isMovie = type == "movie"

        if (!imdbId.startsWith("tt") || (!isMovie && (season.isEmpty() || episode.isEmpty()))) {
            return@runCatchingCancellable emptyList()
        }

        val introDbUrl = "https://api.introdb.app"
        val url = introDbUrl.toHttpUrl().newBuilder()
            .addPathSegment("segments")
            .addQueryParameter("imdb_id", imdbId)
            .apply {
                if (isMovie) {
                    addQueryParameter("is_movie", "true")
                } else {
                    addQueryParameter("season", season)
                    addQueryParameter("episode", episode)
                }
            }
            .build()

        client.get(url).parseAs<SegmentsDto>().toTimeStamps()
    }.getOrDefault(emptyList())

    // ============================ Sorting / Helpers ==========================

    override fun List<Video>.sortVideos(): List<Video> {
        val isEfficient = preferences.getBoolean(IS_EFFICIENT_KEY, IS_EFFICIENT_DEFAULT)

        return sortedWith(
            compareBy(
                { DOWNLOAD_TAG_REGEX.containsMatchIn(it.videoTitle) },
                { isEfficient && !arrayOf("hevc", "265", "av1").any { q -> it.videoTitle.contains(q, true) } },
            ),
        )
    }

    private fun catalogEntry(id: String, type: String): SAnime = SAnime.create().apply {
        if (type.equals("series", ignoreCase = true)) {
            url = "$id,series,seasons"
            fetch_type = FetchType.Seasons
        } else {
            url = "$id,$type"
            fetch_type = FetchType.Episodes
        }
    }

    fun AioMeta.toSAnime(): SAnime = catalogEntry(id.orEmpty(), type.orEmpty()).apply {
        title = name.orEmpty()
        thumbnail_url = poster.orEmpty()
    }

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    // ============================ Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_DEBRID_KEY
            title = "Debrid Provider"
            entries = PREF_DEBRID_ENTRIES
            entryValues = PREF_DEBRID_VALUES
            setDefaultValue("none")
            summary = "Choose 'None' for Torrent. If you select a Debrid provider, enter your token key."
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TOKEN_KEY
            title = "Token"
            setDefaultValue(PREF_TOKEN_DEFAULT)
            summary = PREF_TOKEN_SUMMARY

            setOnPreferenceChangeListener { _, newValue ->
                runCatching {
                    val value = (newValue as String).trim().ifBlank { PREF_TOKEN_DEFAULT }
                    Toast.makeText(screen.context, "Restart App to apply new setting.", Toast.LENGTH_LONG).show()
                    preferences.edit().putString(key, value).commit()
                }.getOrDefault(false)
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_PROVIDER_KEY
            title = "Enable/Disable Providers"
            entries = PREF_PROVIDERS
            entryValues = PREF_PROVIDERS_VALUE
            setDefaultValue(PREF_PROVIDERS_DEFAULT)
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Exclude Qualities/Resolutions"
            entries = PREF_QUALITY
            entryValues = PREF_QUALITY_VALUE
            setDefaultValue(PREF_QUALITY_DEFAULT)
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = "Priority foreign language"
            entries = PREF_LANG
            entryValues = PREF_LANG_VALUE
            setDefaultValue(PREF_LANG_DEFAULT)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SORT_KEY
            title = "Sorting"
            entries = PREF_SORT_ENTRIES
            entryValues = PREF_SORT_VALUES
            setDefaultValue("quality")
            summary = "%s"
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = UPCOMING_EP_KEY
            title = "Show Upcoming Episodes"
            setDefaultValue(UPCOMING_EP_DEFAULT)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_SEASON_ZERO_KEY
            title = "Show Season 0 Entries"
            setDefaultValue(SHOW_SEASON_ZERO_DEFAULT)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = IS_EFFICIENT_KEY
            title = "Efficient Video Priority"
            setDefaultValue(IS_EFFICIENT_DEFAULT)
            summary = "Codec: (HEVC / x265) & AV1. High-quality video with less data usage."
        }.also(screen::addPreference)
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
        const val DEFAULT_STREAMING_SERVICE = "nfx"
        private const val TRENDING_PAGE_SIZE = 50
        private const val TIMESTAMPS_TIMEOUT_MS = 3_000L

        private const val PREF_TOKEN_KEY = "token"
        private const val PREF_TOKEN_DEFAULT = ""
        private const val PREF_TOKEN_SUMMARY = "Exclusive to Debrid providers; not intended for Torrents."

        private const val PREF_DEBRID_KEY = "debrid_provider"
        private val PREF_DEBRID_ENTRIES = arrayOf(
            "None",
            "RealDebrid",
            "Premiumize",
            "AllDebrid",
            "DebridLink",
            "EasyDebrid",
            "Offcloud",
            "TorBox",
        )
        private val PREF_DEBRID_VALUES = arrayOf(
            "none",
            "realdebrid",
            "premiumize",
            "alldebrid",
            "debridlink",
            "easydebrid",
            "offcloud",
            "torbox",
        )

        private const val PREF_SORT_KEY = "sorting_link"
        private val PREF_SORT_ENTRIES = arrayOf("By quality then seeders", "By quality then size", "By seeders", "By size")
        private val PREF_SORT_VALUES = arrayOf("quality", "qualitysize", "seeders", "size")

        private const val PREF_PROVIDER_KEY = "provider_selection"
        private val PREF_PROVIDERS = arrayOf(
            "YTS",
            "EZTV",
            "RARBG",
            "1337x",
            "EXT",
            "ThePirateBay",
            "KickassTorrents",
            "TorrentGalaxy",
            "MagnetDL",
            "HorribleSubs",
            "NyaaSi",
            "TokyoTosho",
            "AniDex",
            "nekoBT",
            "UIndex",
            "Knaben",
            "🇷🇺 Rutor",
            "🇷🇺 Rutracker",
            "🇵🇹 Comando",
            "🇵🇹 BluDV",
            "🇵🇹 MicoLeaoDublado",
            "🇫🇷 Torrent9",
            "🇮🇹 ilCorSaRoNero",
            "🇪🇸 MejorTorrent",
            "🇪🇸 Wolfmax4k",
            "🇲🇽 Cinecalidad",
            "🇵🇱 BestTorrents",
        )
        private val PREF_PROVIDERS_VALUE = arrayOf(
            "yts", "eztv", "rarbg", "1337x", "ext", "thepiratebay", "kickasstorrents", "torrentgalaxy", "magnetdl",
            "horriblesubs", "nyaasi", "tokyotosho", "anidex", "nekobt", "uindex", "knaben", "rutor", "rutracker", "comando",
            "bludv", "micoleaodublado", "torrent9", "ilcorsaronero", "mejortorrent", "wolfmax4k", "cinecalidad", "besttorrents",
        )
        private val PREF_DEFAULT_PROVIDERS_VALUE = arrayOf(
            "yts", "eztv", "rarbg", "1337x", "ext", "thepiratebay", "kickasstorrents", "torrentgalaxy", "magnetdl",
            "horriblesubs", "nyaasi", "tokyotosho", "anidex", "nekobt",
        )
        private val PREF_PROVIDERS_DEFAULT = PREF_DEFAULT_PROVIDERS_VALUE.toSet()

        private val PROVIDER_DISPLAY_NAMES: Map<String, String> = PREF_PROVIDERS_VALUE.zip(PREF_PROVIDERS).toMap()

        private const val PREF_QUALITY_KEY = "quality_selection"
        private val PREF_QUALITY = arrayOf(
            "BluRay REMUX", "HDR/HDR10+/Dolby Vision", "Dolby Vision", "Dolby Vision + HDR", "3D",
            "Non 3D (DO NOT SELECT IF NOT SURE)", "4k", "1080p", "720p", "480p", "Other (DVDRip/HDRip/BDRip...)",
            "Screener", "Cam", "Unknown",
        )
        private val PREF_QUALITY_VALUE = arrayOf(
            "brremux", "hdrall", "dolbyvision", "dolbyvisionwithhdr", "threed", "nonthreed",
            "4k", "1080p", "720p", "480p", "other", "scr", "cam", "unknown",
        )
        private val PREF_DEFAULT_QUALITY_VALUE = arrayOf("720p", "480p", "other", "scr", "cam", "unknown")
        private val PREF_QUALITY_DEFAULT = PREF_DEFAULT_QUALITY_VALUE.toSet()

        private const val PREF_LANG_KEY = "lang_selection"
        private val PREF_LANG = arrayOf(
            "🇯🇵 Japanese", "🇷🇺 Russian", "🇮🇹 Italian", "🇵🇹 Portuguese", "🇪🇸 Spanish", "🇲🇽 Latino",
            "🇰🇷 Korean", "🇨🇳 Chinese", "🇹🇼 Taiwanese", "🇫🇷 French", "🇩🇪 German", "🇳🇱 Dutch",
            "🇮🇳 Hindi", "🇮🇳 Telugu", "🇮🇳 Tamil", "🇵🇱 Polish", "🇱🇹 Lithuanian", "🇱🇻 Latvian",
            "🇪🇪 Estonian", "🇨🇿 Czech", "🇸🇰 Slovakian", "🇸🇮 Slovenian", "🇭🇺 Hungarian", "🇷🇴 Romanian",
            "🇧🇬 Bulgarian", "🇷🇸 Serbian", "🇭🇷 Croatian", "🇺🇦 Ukrainian", "🇬🇷 Greek", "🇩🇰 Danish",
            "🇫🇮 Finnish", "🇸🇪 Swedish", "🇳🇴 Norwegian", "🇹🇷 Turkish", "🇸🇦 Arabic", "🇮🇷 Persian",
            "🇮🇱 Hebrew", "🇻🇳 Vietnamese", "🇮🇩 Indonesian", "🇲🇾 Malay", "🇹🇭 Thai",
        )
        private val PREF_LANG_VALUE = arrayOf(
            "japanese", "russian", "italian", "portuguese", "spanish", "latino", "korean", "chinese",
            "taiwanese", "french", "german", "dutch", "hindi", "telugu", "tamil", "polish", "lithuanian",
            "latvian", "estonian", "czech", "slovakian", "slovenian", "hungarian", "romanian", "bulgarian",
            "serbian", "croatian", "ukrainian", "greek", "danish", "finnish", "swedish", "norwegian",
            "turkish", "arabic", "persian", "hebrew", "vietnamese", "indonesian", "malay", "thai",
        )
        private val PREF_LANG_DEFAULT = setOf<String>()

        private const val UPCOMING_EP_KEY = "upcoming_ep"
        private const val UPCOMING_EP_DEFAULT = false

        private const val SHOW_SEASON_ZERO_KEY = "show_season_zero"
        private const val SHOW_SEASON_ZERO_DEFAULT = false

        private const val IS_EFFICIENT_KEY = "efficient"
        private const val IS_EFFICIENT_DEFAULT = false

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private val SIMPLE_DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private val STREAM_PATH_REGEX = Regex("""/stream/(movie|series)/([^:/.]+)(?::(\d+):(\d+))?\.json""")
        private val DOWNLOAD_TAG_REGEX = Regex("\\[(.+?) download]")
        private val BRACKET_REGEX = Regex("\\[|\\]")
    }
}
