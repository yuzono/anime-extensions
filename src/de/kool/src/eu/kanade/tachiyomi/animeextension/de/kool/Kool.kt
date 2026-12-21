package eu.kanade.tachiyomi.animeextension.de.kool

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Locale

@Source
abstract class Kool :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    private val vodUrl get() = "$baseUrl/vod"

    private val liveUrl get() = "$baseUrl/live"

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // Catalog cursors are opaque, so remember the one each page returned for the next page.
    private val cursors: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_CURSORS
        },
    )

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalogPage(catalogUrl(Catalog.MOVIE, sort = "popularity"), page)

    // ============================== Search ================================

    override fun getFilterList(): AnimeFilterList = getFilters()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        ITEM_LINK_REGEX.find(query)?.let { match ->
            val (type, id) = match.destructured
            val anime = SAnime.create().apply { url = "${if (type == "video") MOVIE else SERIES}/$id" }
            return AnimesPage(listOf(fetchDetails(anime)), false)
        }

        val filterList = filters.ifEmpty { getFilterList() }
        val catalog = filterList.firstInstance<CatalogFilter>().catalog
        val url = if (query.isNotBlank()) {
            catalogUrl(catalog, search = query.trim())
        } else {
            val genres = when (catalog) {
                Catalog.MOVIE -> filterList.firstInstance<MovieGenreFilter>().selected
                Catalog.SERIES -> filterList.firstInstance<SeriesGenreFilter>().selected
                Catalog.LIVE -> emptyList()
            }
            val filterParams = if (catalog == Catalog.LIVE) {
                listOf("group" to filterList.firstInstance<CountryFilter>().value)
            } else {
                listOf(
                    "genre" to genres.joinToString(","),
                    "year" to filterList.firstInstance<YearFilter>().value,
                    "with_original_language" to filterList.firstInstance<OriginalLanguageFilter>().value,
                )
            }
            catalogUrl(
                catalog,
                sort = filterList.firstInstance<SortFilter>().valueFor(catalog),
                filters = filterParams.filter { it.second.isNotEmpty() },
            )
        }
        return catalogPage(url, page)
    }

    private fun catalogUrl(
        catalog: Catalog,
        sort: String? = null,
        search: String? = null,
        filters: List<Pair<String, String>> = emptyList(),
    ): HttpUrl {
        val path = when (catalog) {
            Catalog.MOVIE -> "$TMDB_URL/catalog/video/movie.json"
            Catalog.SERIES -> "$TMDB_URL/catalog/series/series.json"
            Catalog.LIVE -> "$liveUrl/catalog/live/channels.json"
        }
        return apiUrl(path).newBuilder().apply {
            sort?.let { addQueryParameter("sort", it) }
            search?.let { addQueryParameter("search", it) }
            filters.forEach { (key, value) -> addQueryParameter("filter[$key]", value) }
        }.build()
    }

    private suspend fun catalogPage(url: HttpUrl, page: Int): AnimesPage {
        val key = url.toString()
        val pageUrl = if (page > 1) {
            val cursor = cursors["$key#$page"] ?: return AnimesPage(emptyList(), false)
            url.newBuilder().addQueryParameter("cursor", cursor).build()
        } else {
            url
        }
        val catalog = client.get(pageUrl).parseAs<CatalogDto>()
        catalog.nextCursor?.let { cursors["$key#${page + 1}"] = it }
        val animes = catalog.items.mapNotNull { it.toSAnime() }
        return AnimesPage(animes, catalog.nextCursor != null && catalog.items.isNotEmpty())
    }

    private fun ItemDto.toSAnime(): SAnime? {
        val kind = when (type) {
            "video" -> MOVIE
            "series" -> SERIES
            "live" -> LIVE
            else -> return null
        }
        return SAnime.create().also {
            it.url = "$kind/$id"
            it.title = name
            it.thumbnail_url = imageUrl()
        }
    }

    private fun ItemDto.imageUrl(): String? {
        val image = images?.poster ?: images?.backdrops?.firstOrNull() ?: images?.logo ?: return null
        return baseUrl.toHttpUrl().resolve(image)?.toString()
    }

    // ============================== Details ===============================

    override fun getAnimeUrl(anime: SAnime): String {
        val ref = Ref.parse(anime.url)
        return when (ref.kind) {
            MOVIE -> "$baseUrl/#/item/tmdb/video/${ref.id}"
            SERIES -> "$baseUrl/#/item/tmdb/series/${ref.id}"
            else -> "$baseUrl/"
        }
    }

    override fun getEpisodeUrl(episode: SEpisode): String = getAnimeUrl(SAnime.create().apply { url = episode.url })

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val ref = Ref.parse(anime.url)
        val item = if (fetchDetails || (fetchEpisodes && ref.kind != LIVE)) fetchItem(ref) else null
        return SAnimeUpdate(
            anime = if (fetchDetails) item!!.toDetails(anime.url) else anime,
            episodes = if (fetchEpisodes) episodesOf(ref, item) else episodes,
        )
    }

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val ref = Ref.parse(anime.url)
        return fetchItem(ref).toDetails(anime.url)
    }

    private suspend fun fetchItem(ref: Ref): ItemDto {
        val url = when (ref.kind) {
            MOVIE -> "$TMDB_URL/item/video/${ref.id}.json"
            SERIES -> "$TMDB_URL/item/series/${ref.id}.json"
            else -> "$liveUrl/item/live/${ref.id}.json"
        }
        return client.get(apiUrl(url)).parseAs<ItemDto>()
    }

    private fun ItemDto.toDetails(url: String) = SAnime.create().also {
        it.url = url
        it.title = name
        it.thumbnail_url = imageUrl()
        it.genre = (genres + tags).joinToString().ifEmpty { null }
        it.author = production.joinToString().ifEmpty { null }
        it.artist = director.joinToString { person -> person.name }.ifEmpty { null }
        it.description = buildString {
            description?.let { text -> append(text) }
            releaseDate?.let { date ->
                if (isNotEmpty()) append("\n\n")
                append("Erscheinungsdatum: $date")
            }
        }.ifEmpty { null }
        it.status = when (Ref.parse(url).kind) {
            MOVIE -> SAnime.COMPLETED
            LIVE -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        it.initialized = true
    }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val ref = Ref.parse(anime.url)
        if (ref.kind == LIVE) return emptyList()
        return fetchItem(ref).catalogs
            .filter { it.season == null && it.items.isNotEmpty() }
            .map { catalog -> Related(catalog.name, catalog.items.mapNotNull { it.toSAnime() }) }
    }

    // ============================== Episodes ==============================

    private suspend fun episodesOf(ref: Ref, item: ItemDto?): List<SEpisode> = when (ref.kind) {
        MOVIE -> listOf(
            SEpisode.create().apply {
                url = ref.url
                name = "Film"
                episode_number = 1F
                date_upload = dateFormat.tryParse(item?.releaseDate)
            },
        )

        LIVE -> listOf(
            SEpisode.create().apply {
                url = ref.url
                name = "Live"
                episode_number = 1F
            },
        )

        else -> seriesEpisodes(ref, requireNotNull(item))
    }

    private suspend fun seriesEpisodes(ref: Ref, item: ItemDto): List<SEpisode> {
        // Season 0 holds TMDB's extras (trailers, specials), often hundreds of them.
        val seasons = item.catalogs.filter { (it.season ?: 0) > 0 }
        val semaphore = Semaphore(SEASON_CONCURRENCY)
        val items = coroutineScope {
            seasons.map { season ->
                async {
                    season.items.ifEmpty {
                        semaphore.withPermit { fetchSeasonItems(season) }
                    }
                }
            }.awaitAll().flatten()
        }
        val now = System.currentTimeMillis()
        return items
            .filter { it.season != null && it.episode != null }
            .map { episode ->
                val date = dateFormat.tryParse(episode.releaseDate)
                date to SEpisode.create().apply {
                    url = "$SERIES/${ref.id}/${episode.season}/${episode.episode}"
                    name = "Staffel ${episode.season} Folge ${episode.episode}: ${episode.name}"
                    episode_number = episode.episode!!.toFloat()
                    date_upload = date
                }
            }
            .filter { (date, _) -> date <= now }
            .map { it.second }
            .sortedWith(compareByDescending<SEpisode> { Ref.parse(it.url).season }.thenByDescending { it.episode_number })
    }

    private suspend fun fetchSeasonItems(season: ItemCatalogDto): List<ItemDto> {
        val baseUrl = apiUrl("$TMDB_URL/catalog/${season.type}/${season.id}.json")
        val items = mutableListOf<ItemDto>()
        var cursor: String? = null
        repeat(MAX_SEASON_PAGES) {
            val url = cursor?.let { baseUrl.newBuilder().addQueryParameter("cursor", it).build() } ?: baseUrl
            val page = client.get(url).parseAs<CatalogDto>()
            items += page.items
            cursor = page.nextCursor?.takeIf { page.items.isNotEmpty() } ?: return items
        }
        return items
    }

    // ============================ Hosters =================================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val ref = Ref.parse(episode.url)
        if (ref.kind == LIVE) {
            val playUrl = "$liveUrl/play/${ref.id}"
            val video = Video(videoTitle = "Live", internalData = playUrl, initialized = false)
            return listOf(Hoster(hosterUrl = playUrl, hosterName = "Live-TV", videoList = listOf(video)))
        }

        val tmdbId = when {
            ref.kind == MOVIE -> ref.id
            ref.season != null && ref.episode != null -> "${ref.id}:${ref.season}:${ref.episode}"
            else -> throw Exception(LEGACY_MESSAGE)
        }
        // Source lists change often, so never serve them from the cache.
        val sources = client.get(apiUrl("$vodUrl/source/video/tmdb:$tmdbId.json"), CacheControl.FORCE_NETWORK)
            .parseAs<SourcesDto>()
            .sources

        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val preferred = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)!!
        val excluded = excludedHosters
        // The player only autoplays from loaded hosters: load the best few now, the rest when picked.
        return sources
            .distinctBy { it.url }
            .mapNotNull { source ->
                val host = source.url.toHttpUrlOrNull()?.host ?: return@mapNotNull null
                hostLabel(host)?.takeIf { it !in excluded }?.let { source to it }
            }
            .sortedWith(
                compareByDescending<Pair<SourceDto, String>> { (source, _) -> language in source.languages }
                    .thenByDescending { (_, label) -> label == preferred },
            )
            .mapIndexed { index, (source, label) ->
                val name = listOfNotNull(
                    source.name,
                    label,
                    source.languages.joinToString("/") { it.uppercase() }.ifEmpty { null },
                    source.quality,
                ).joinToString(" · ")
                Hoster(hosterUrl = source.url, hosterName = name, internalData = source.url, lazy = index >= EAGER_HOSTERS)
            }
    }

    // ============================ Videos ==================================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData.toHttpUrlOrNull() ?: return emptyList()
        val prefix = "${hoster.hosterName} - "
        return withContext(Dispatchers.IO) {
            when (hostLabel(url.host)) {
                "VOE" -> voeExtractor.videosFromUrl(url.toString(), prefix)
                "Doodstream" -> doodExtractor.videosFromUrl(url.toEmbed().toString(), hoster.hosterName)
                "Filemoon" -> filemoonExtractor.videosFromUrl(url.toEmbed().toString(), prefix)
                "Lulu" -> luluExtractor.videosFromUrl(url.toEmbed().toString(), prefix)
                "MixDrop" -> mixDropExtractor.videosFromUrl(url.toEmbed().toString(), prefix = prefix)
                "Streamtape" -> streamTapeExtractor.videosFromUrl(url.toString(), hoster.hosterName)
                else -> universalExtractor.videosFromUrl(url.toString(), headers, prefix = prefix)
            }
        }
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized || !video.internalData.contains("/live/play/")) return video
        val url = client.get(
            apiUrl("$liveUrl/resolve").newBuilder().addQueryParameter("url", video.internalData).build(),
            CacheControl.FORCE_NETWORK,
        ).parseAs<ResolvedDto>().url ?: return null
        return video.copy(videoUrl = url, initialized = true)
    }

    /** `/d/`, `/w/` and `/f/` links open download or watch pages; the extractors expect the embed page. */
    private fun HttpUrl.toEmbed(): HttpUrl {
        if (pathSegments.size < 2 || pathSegments[0] !in setOf("d", "w", "f")) return this
        return newBuilder().setPathSegment(0, "e").build()
    }

    private fun hostLabel(host: String): String? = when {
        host.contains("voe") || host.contains("scatch176duplicities") -> "VOE"
        DOOD_HOSTS.any { host.contains(it) } -> "Doodstream"
        host.contains("filemoon") -> "Filemoon"
        host.contains("lulu") -> "Lulu"
        host.contains("mixdrop") || host.contains("m1xdrop") || host.contains("miixdrop") -> "MixDrop"
        host.contains("streamtape") -> "Streamtape"
        host.contains("supervideo") -> "Supervideo"
        host.contains("vidsonic") -> "Vidsonic"
        // Vidoza (every file 404s) and unknown hosts, which would go to the WebView extractor.
        else -> null
    }

    // ============================ Utilities ===============================

    private fun apiUrl(url: String): HttpUrl = url.toHttpUrl().newBuilder()
        .addQueryParameter("region", "DE")
        .addQueryParameter("language", "de")
        .build()

    /** Parses `movie/<id>`, `series/<id>[/<season>/<episode>]`, `live/<id>` and the URLs of the old API. */
    private class Ref(val kind: String, val id: String, val season: Int? = null, val episode: Int? = null) {
        val url get() = "$kind/$id"

        companion object {
            fun parse(url: String): Ref {
                // Old entries: titles were `/data/watch/?_id=…&type=…`, episodes `…?id=…&type=…` (+ `&season=…&ep=…`).
                val legacy = url.toHttpUrlOrNull() ?: "https://www.kool.to/${url.removePrefix("/")}".toHttpUrlOrNull()
                val type = legacy?.queryParameter("type")
                if (type != null) {
                    val id = (legacy.queryParameter("_id") ?: legacy.queryParameter("id"))
                        ?.takeIf { it.isNotEmpty() } ?: throw Exception(LEGACY_MESSAGE)
                    return when (type) {
                        "movie" -> Ref(MOVIE, id)
                        "series" -> Ref(
                            SERIES,
                            id,
                            legacy.queryParameter("season")?.toIntOrNull(),
                            legacy.queryParameter("ep")?.toIntOrNull(),
                        )
                        else -> throw Exception(LEGACY_MESSAGE)
                    }
                }
                val parts = url.removePrefix("/").split('/')
                val kind = parts[0].takeIf { it in setOf(MOVIE, SERIES, LIVE) && parts.size >= 2 } ?: throw Exception(LEGACY_MESSAGE)
                return Ref(kind, parts[1], parts.getOrNull(2)?.toIntOrNull(), parts.getOrNull(3)?.toIntOrNull())
            }
        }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Bevorzugte Sprache",
            summary = "%s",
            entries = listOf("Deutsch", "Englisch", "Französisch"),
            entryValues = listOf("de", "en", "fr"),
        )
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            default = PREF_HOSTER_DEFAULT,
            title = "Bevorzugter Hoster",
            summary = "%s",
            entries = HOSTERS,
            entryValues = HOSTERS,
        )
        screen.addSetPreference(
            key = PREF_EXCLUDED_KEY,
            default = legacyExcludedHosters(),
            title = "Hoster ausblenden",
            summary = "Diese Hoster werden nie geladen.",
            entries = HOSTERS,
            entryValues = HOSTERS,
        )
    }

    private val excludedHosters: Set<String>
        get() = preferences.getStringSet(PREF_EXCLUDED_KEY, null) ?: legacyExcludedHosters()

    // The old "hoster_selection" listed the hosters to use; carry over the ones a user turned off.
    private fun legacyExcludedHosters(): Set<String> {
        val selected = preferences.getStringSet(PREF_LEGACY_SELECTION_KEY, null) ?: return emptySet()
        return LEGACY_HOSTER_IDS.filterKeys { it !in selected }.values.toSet()
    }

    companion object {
        private const val TMDB_URL = "https://www.mhub.mx/tmdb"

        private const val MOVIE = "movie"
        private const val SERIES = "series"
        private const val LIVE = "live"

        private const val LEGACY_MESSAGE = "Dieser Eintrag stammt aus einer alten Version. Bitte suche ihn erneut und migriere ihn."

        private const val EAGER_HOSTERS = 3
        private const val MAX_CURSORS = 200
        private const val MAX_SEASON_PAGES = 20
        private const val SEASON_CONCURRENCY = 4

        private val ITEM_LINK_REGEX = Regex("""#/item/tmdb/(video|series)/(\d+)""")

        private val DOOD_HOSTS = listOf(
            "dood", "d000d", "ds2video", "vide0", "doply", "vidply", "myvidplay", "playmogo", "myplyvid", "poophq",
        )

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "de"

        private const val PREF_HOSTER_KEY = "preferred_hoster_name"
        private const val PREF_EXCLUDED_KEY = "excluded_hosters"
        private const val PREF_LEGACY_SELECTION_KEY = "hoster_selection"
        private val LEGACY_HOSTER_IDS = mapOf("voe" to "VOE", "stape" to "Streamtape", "fmoon" to "Filemoon")
        private const val PREF_HOSTER_DEFAULT = "VOE"
        private val HOSTERS = listOf("VOE", "Doodstream", "Filemoon", "Lulu", "MixDrop", "Streamtape", "Supervideo", "Vidsonic")
    }
}
