package eu.kanade.tachiyomi.animeextension.en.xanime

import android.util.LruCache
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.AUDIO_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.AudioFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.EP_COUNT_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.EpCountFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.GenreGroup
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.SEASON_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.SORT_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.STATUS_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.SeasonFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.SortFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.StatusFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.TYPE_MAP
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.TypeFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.YearFromFilter
import eu.kanade.tachiyomi.animeextension.en.xanime.Filters.YearToFilter
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.injectLazy

@keiyoushi.annotation.Source
abstract class XAnime :
    AniSource(),
    ConfigurableAnimeSource {
    override val supportsLatest = true

    private val cryptoClient by lazy {
        client.newBuilder()
            .addInterceptor(Crypto())
            .rateLimit(5)
            .build()
    }

    private val api by lazy { Queries(cryptoClient, { baseUrl }, headers) }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val slugCache by lazy { LruCache<String, String>(256) }

    private val epSlugCache by lazy { LruCache<String, String>(1024) }

    private val preferences by getPreferencesLazy()

    private val json by injectLazy<Json>()

    private fun rememberSlug(aniId: String, slug: String?) {
        if (aniId.isNotBlank() && !slug.isNullOrBlank()) slugCache.put(aniId, slug)
    }

    private fun rememberEpSlug(epId: String?, slug: String?) {
        if (!epId.isNullOrBlank() && !slug.isNullOrBlank()) epSlugCache.put(epId, slug)
    }

    // ========================== Popular & Latest ==========================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchSearchAnime(page, "", "field_score", getFilterList())

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchSearchAnime(page, "", "field_update", getFilterList())

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("http")) {
            val aniId = parseAniId(query) ?: throw Exception("Invalid URL")
            return getSearchAnime(page, "$PREFIX_ID$aniId", filters)
        }

        if (query.startsWith(PREFIX_ID)) {
            val id = query.substringAfter(PREFIX_ID)
            if (id.isBlank()) return AnimesPage(emptyList(), false)
            val anime = SAnime.create().apply { this.url = id }
            return runCatching {
                val details = getAnimeDetails(anime)
                if (details.title.isBlank()) throw Exception("Anime not found")
                listOf(details)
            }.getOrElse { emptyList() }
                .let { AnimesPage(it, false) }
        }

        val sortby = filters.firstInstanceOrNull<SortFilter>()?.getValue(SORT_MAP) ?: "field_date_create"
        return fetchSearchAnime(page, query, sortby, filters)
    }

    private fun parseAniId(query: String): String? {
        val url = query.toHttpUrlOrNull() ?: return null
        if (url.host !in DOMAIN_HOSTS) return null

        val titleIndex = url.pathSegments.indexOf("title")
        if (titleIndex == -1) return null

        return url.pathSegments.getOrNull(titleIndex + 1)
            ?.substringBefore("-")
            ?.takeIf { it.isNotBlank() }
    }

    private suspend fun fetchSearchAnime(page: Int, query: String, sortby: String, filters: AnimeFilterList): AnimesPage {
        val genres = filters.firstInstanceOrNull<GenreGroup>()
        val incGenres = genres?.state
            ?.filter { it.state == AnimeFilter.TriState.STATE_INCLUDE }
            ?.map { GENRE_MAP[it.name] ?: it.name }
            ?: emptyList()
        val excGenres = genres?.state
            ?.filter { it.state == AnimeFilter.TriState.STATE_EXCLUDE }
            ?.map { GENRE_MAP[it.name] ?: it.name }
            ?: emptyList()

        val searchSelect = SearchSelect(
            word = query,
            sortby = sortby,
            page = page,
            incGenres = incGenres,
            excGenres = excGenres,
            type = filters.firstInstanceOrNull<TypeFilter>()?.getValue(TYPE_MAP) ?: "",
            origStatus = filters.firstInstanceOrNull<StatusFilter>()?.getValue(STATUS_MAP) ?: "",
            sources = filters.firstInstanceOrNull<AudioFilter>()?.getValue(AUDIO_MAP) ?: "",
            epTotal = filters.firstInstanceOrNull<EpCountFilter>()?.getValue(EP_COUNT_MAP) ?: "",
            season = filters.firstInstanceOrNull<SeasonFilter>()?.getValue(SEASON_MAP) ?: "",
            yearFrom = filters.firstInstanceOrNull<YearFromFilter>()?.state?.takeIf { it.isNotBlank() },
            yearTo = filters.firstInstanceOrNull<YearToFilter>()?.state?.takeIf { it.isNotBlank() },
        )

        val res = api.searchAnime(searchSelect)
        val searchData = res.searchData ?: return AnimesPage(emptyList(), false)
        val animes = searchData.items.map { item ->
            item.toSAnime(baseUrl).also { anime -> rememberSlug(anime.url, item.slug) }
        }
        val hasNext = (searchData.paging?.next ?: 0) != 0
        return AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        listOf(
            SortFilter(),
            GenreGroup(),
            TypeFilter(),
            StatusFilter(),
            AudioFilter(),
            EpCountFilter(),
            SeasonFilter(),
            YearFromFilter(),
            YearToFilter(),
        ),
    )

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) {
            val node = api.getAnimeDetails(anime.url) ?: throw Exception("Anime not found")
            rememberSlug(anime.url, node.slug)
            node.toSAnimeDetails(baseUrl).apply { url = anime.url }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) fetchEpisodeList(anime) else episodes

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override fun getAnimeUrl(anime: SAnime): String {
        val slug = slugCache.get(anime.url)?.let { "-$it" } ?: ""
        return "$baseUrl/title/${anime.url}$slug"
    }

    // ============================== Related Anime ==============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val res = api.getRelatedAnime(anime.url)
        val node = res.node ?: return emptyList()
        val currentId = node.data?.aniId

        val related = buildList<SAnime> {
            node.relations.forEach { rel ->
                val aniId = rel.aniId?.takeIf { it.isNotBlank() } ?: return@forEach
                if (aniId == currentId || any { it.url == aniId }) return@forEach
                add(rel.toSAnime(aniId, baseUrl))
            }
        }
        return if (related.isEmpty()) emptyList() else listOf(Related("Related", related))
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> = coroutineScope {
        val firstPage = api.getEpisodes(anime.url, 1).episodesData ?: return@coroutineScope emptyList()
        val pages = firstPage.paging?.pages ?: 1
        val semaphore = Semaphore(4)

        val remainingPages = (2..pages)
            .map { page ->
                async { semaphore.withPermit { api.getEpisodes(anime.url, page).episodesData?.items } }
            }
            .awaitAll()
            .filterNotNull()

        (listOf(firstPage.items) + remainingPages)
            .flatten()
            .distinctBy { it.epId }
            .map { item -> item.toSEpisode().also { rememberEpSlug(item.epId, item.epSlug) } }
            .sortedByDescending { it.episode_number }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val aniId = episode.url.substringBefore("/")
        val epId = episode.url.substringAfter("/")
        val aniSlug = slugCache.get(aniId)?.let { "-$it" } ?: ""
        val epSlug = epSlugCache.get(epId)?.let { "-$it" } ?: ""
        return "$baseUrl/title/$aniId$aniSlug/$epId$epSlug"
    }

    // =========================== Hosters & Videos ==========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val epId = episode.url.substringAfter("/")
        val res = api.getVideoUrl(epId)
        val sources = res.videoUrlData?.data?.sourcesList ?: return emptyList()

        val excludedTypes = preferences.getStringSet(PREF_EXCLUDE_TYPE_KEY, emptySet()) ?: emptySet()
        val hosterList = mutableListOf<Hoster>()

        for (source in sources) {
            val srcData = source.data ?: continue
            val srcType = srcData.srcType?.replaceFirstChar {
                if (it.isLowerCase()) it.titlecase() else it.toString()
            } ?: "Unknown"

            if (excludedTypes.any { it.equals(srcType, ignoreCase = true) }) continue

            val serverName = srcData.srcName ?: "Server"
            val tracks = srcData.tracks.mapNotNull { track ->
                track.trackPath?.let { path ->
                    val url = if (path.startsWith("http")) path else baseUrl + path
                    val isDefault = track.default?.toString()?.contains("true", ignoreCase = true) ?: false
                    val label = track.label ?: "Unknown"
                    HosterTrack(url, if (isDefault) "$label (Default)" else label)
                }
            }

            srcData.souPath?.takeIf { it.isNotBlank() }?.let { path ->
                val url = if (path.startsWith("http")) path else baseUrl + path
                val payload = json.encodeToString(HosterData(url, tracks))
                hosterList.add(
                    Hoster(
                        hosterName = "$srcType - $serverName",
                        hosterUrl = url,
                        internalData = payload,
                    ),
                )
            }

            srcData.m3u8Lists.forEach { m3u8 ->
                m3u8.iframe?.takeIf { it.isNotBlank() }?.let { path ->
                    val url = if (path.startsWith("http")) path else baseUrl + path
                    val name = m3u8.name ?: serverName
                    val payload = json.encodeToString(HosterData(url, tracks))
                    hosterList.add(
                        Hoster(
                            hosterName = "$srcType - $name",
                            hosterUrl = url,
                            internalData = payload,
                        ),
                    )
                }
            }
        }

        return hosterList
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferredType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT
        return sortedByDescending { it.hosterName.startsWith(preferredType, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val hosterData = runCatching { json.decodeFromString<HosterData>(hoster.internalData) }.getOrNull()
        val streamUrl = hosterData?.url ?: hoster.hosterUrl
        if (streamUrl.isBlank()) return emptyList()

        val subtitleTracks = hosterData?.tracks?.map { Track(it.url, it.label) } ?: emptyList()

        val videos = playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            referer = "$baseUrl/",
            masterHeaders = headers,
            videoHeaders = headers,
            videoNameGen = { quality -> quality },
            subtitleList = subtitleTracks,
        )

        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return videos.sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(preferredQuality) }
                .thenByDescending { getQualityNumeric(it.videoTitle) },
        )
    }

    private fun getQualityNumeric(quality: String): Int = QUALITY_REGEX.find(quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = QUALITY_VALUES,
            entryValues = QUALITY_KEYS,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred Type",
            entries = TYPE_VALUES,
            entryValues = TYPE_VALUES,
            default = PREF_TYPE_DEFAULT,
            summary = "%s",
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_TYPE_KEY,
            title = "Exclude Audio Types",
            summary = "Select audio formats to hide",
            entries = TYPE_VALUES,
            entryValues = TYPE_VALUES,
            default = emptySet(),
        )
    }

    companion object {
        const val PREFIX_ID = "id:"

        // Keep in sync with the mirrors in build.gradle.kts, which the generated class doesn't expose
        private val DOMAIN_HOSTS = listOf("xanime.me", "xanime.app")

        private val QUALITY_VALUES = listOf("1080p", "720p", "480p", "360p")
        private val QUALITY_KEYS = listOf("1080", "720", "480", "360")
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_TYPE_KEY = "pref_type"
        private const val PREF_TYPE_DEFAULT = "Sub"
        private const val PREF_EXCLUDE_TYPE_KEY = "pref_exclude_type"
        private val TYPE_VALUES = listOf("Sub", "Raw", "Dub")
    }
}
