package eu.kanade.tachiyomi.animeextension.hi.subdubanime

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class SubDubAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5) { it.host == API_HOST }

    // ============================== Catalog ===============================

    private class Title(
        val type: String,
        val id: String,
        val season: Int?,
        val name: String,
        val entry: CatalogEntry,
        val info: SeasonInfo?,
    ) {
        val path get() = if (season == null) "/$type/$id" else "/$type/$id/$season"
        val updated get() = info?.updatedAt ?: info?.createdAt ?: entry.updatedAt ?: entry.createdAt ?: ""
        val rating get() = entry.tmdbData?.rating?.toDoubleOrNull() ?: 0.0
        val status get() = parseStatus(info?.status ?: entry.status)
    }

    private val catalogMutex = Mutex()

    @Volatile
    private var catalog: List<Title> = emptyList()
    private var catalogTime = 0L

    private suspend fun getCatalog(): List<Title> = catalogMutex.withLock {
        val now = System.currentTimeMillis()
        if (catalog.isEmpty() || now - catalogTime > CATALOG_TTL) {
            val response = client.get(CATALOG_URL, CacheControl.FORCE_NETWORK).parseAs<CatalogResponse>()
            val data = response.data?.takeIf { response.success } ?: throw Exception("Could not load the catalog")
            catalog = data.series.toTitles(TYPE_SERIES) + data.dramas.toTitles(TYPE_DRAMA) + data.movies.toTitles(TYPE_MOVIE)
            catalogTime = now
        }
        catalog
    }

    private val listingCatalogs = ConcurrentHashMap<String, List<Title>>()

    // Later pages keep the catalog the listing's first page used, so a refresh can't shift entries between pages.
    private suspend fun getCatalog(listing: String, page: Int): List<Title> {
        if (page > 1) listingCatalogs[listing]?.let { return it }
        return getCatalog().also { listingCatalogs[listing] = it }
    }

    private fun Map<String, CatalogEntry>.toTitles(type: String): List<Title> = flatMap { (id, entry) ->
        val seasons = entry.seasons
        if (type == TYPE_MOVIE || seasons == null) {
            listOf(Title(type, id, null, entry.title, entry, null))
        } else {
            seasons.mapNotNull { (key, info) -> key.toIntOrNull()?.let { it to info } }
                .sortedBy { it.first }
                .map { (season, info) ->
                    Title(type, id, season, seasonTitle(entry.title, season, seasons.size), entry, info)
                }
        }
    }

    private fun seasonTitle(title: String, season: Int, seasonCount: Int): String {
        if ((seasonCount == 1 && season == 1) || title.contains("Season $season", ignoreCase = true)) {
            return title
        }
        val suffix = LANGUAGE_SUFFIX_REGEX.find(title) ?: return "$title Season $season"
        return title.substring(0, suffix.range.first) + " Season $season" + suffix.value
    }

    private suspend fun findTitle(path: String): Title? = getCatalog().firstOrNull { it.path == path }

    private fun List<Title>.toPage(page: Int): AnimesPage {
        val chunk = drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
        return AnimesPage(chunk.map { it.toSAnime() }, page * PAGE_SIZE < size)
    }

    private fun Title.toSAnime() = SAnime.create().apply {
        url = path
        title = name
        thumbnail_url = entry.images?.poster ?: entry.images?.backdrop
    }

    // =============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getCatalog("popular", page)
        .sortedWith(compareByDescending<Title> { it.rating }.thenByDescending { it.updated })
        .toPage(page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getCatalog("latest", page)
        .sortedByDescending { it.updated }
        .toPage(page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        var titles = getCatalog("search", page)

        val normalizedQuery = query.normalize()
        if (normalizedQuery.isNotEmpty()) {
            titles = titles.filter { it.name.normalize().contains(normalizedQuery) }
        } else if (query.isNotBlank()) {
            titles = titles.filter { it.name.contains(query.trim(), ignoreCase = true) }
        }

        filters.firstInstanceOrNull<TypeFilter>()?.value?.takeIf { it.isNotEmpty() }?.let { type ->
            titles = titles.filter { it.type == type }
        }
        filters.firstInstanceOrNull<LanguageFilter>()?.value?.takeIf { it.isNotEmpty() }?.let { language ->
            titles = titles.filter { it.entry.language.equals(language, ignoreCase = true) }
        }
        filters.firstInstanceOrNull<StatusFilter>()?.value?.takeIf { it.isNotEmpty() }?.let { status ->
            val wanted = parseStatus(status)
            titles = titles.filter { it.status == wanted }
        }
        filters.firstInstanceOrNull<GenreFilter>()?.included?.takeIf { it.isNotEmpty() }?.let { genres ->
            titles = titles.filter { title ->
                val titleGenres = title.entry.tmdbData?.genres.orEmpty()
                genres.all { genre -> titleGenres.any { it.equals(genre, ignoreCase = true) } }
            }
        }

        titles = when (filters.firstInstanceOrNull<SortFilter>()?.value ?: SORT_UPDATED) {
            SORT_RATING -> titles.sortedWith(compareByDescending<Title> { it.rating }.thenByDescending { it.updated })
            SORT_TITLE_ASC -> titles.sortedBy { it.name.lowercase() }
            SORT_TITLE_DESC -> titles.sortedByDescending { it.name.lowercase() }
            else -> titles.sortedByDescending { it.updated }
        }

        return titles.toPage(page)
    }

    override fun getFilterList() = getFilters()

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val title = findTitle(anime.url) ?: throw Exception("This title is no longer available on the site")
        return SAnimeUpdate(
            anime = if (fetchDetails) title.toDetails(anime.url) else anime,
            episodes = if (fetchEpisodes) title.toEpisodes() else episodes,
        )
    }

    private fun Title.toDetails(animeUrl: String) = SAnime.create().apply {
        url = animeUrl
        title = name
        thumbnail_url = entry.images?.poster ?: entry.images?.backdrop
        genre = entry.tmdbData?.genres?.joinToString()
        status = this@toDetails.status
        if (type == TYPE_MOVIE) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            val tmdb = entry.tmdbData
            (tmdb?.synopsis ?: tmdb?.overview)?.takeIf { it.isNotBlank() }?.let { append(it, "\n\n") }
            entry.language?.let { append("Language: ", LANGUAGES[it] ?: it, "\n") }
            append("Type: ", type, "\n")
            tmdb?.releaseDate?.takeIf { it.isNotBlank() }?.let { append("Release: ", it, "\n") }
            tmdb?.rating?.toDoubleOrNull()?.takeIf { it > 0 }?.let { append("Rating: ", "%.1f".format(Locale.ROOT, it), "/10\n") }
        }.trim()
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun Title.toEpisodes(): List<SEpisode> {
        val date = synchronized(dateFormat) { dateFormat.tryParse(updated.takeIf { it.isNotEmpty() }) }
        if (season == null || info == null) {
            return listOf(
                SEpisode.create().apply {
                    url = path
                    name = "Movie"
                    episode_number = 1f
                    date_upload = date
                },
            )
        }
        val total = info.totalEpisodes
        return (total downTo 1).map { number ->
            SEpisode.create().apply {
                url = "$path/$number"
                name = "Episode $number"
                episode_number = number.toFloat()
                if (number == total) date_upload = date
            }
        }
    }

    override fun getAnimeUrl(anime: SAnime): String = webUrl(anime.url)

    override fun getEpisodeUrl(episode: SEpisode): String = webUrl(episode.url)

    private fun webUrl(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return "$baseUrl$WATCH_PATH".toHttpUrl().newBuilder()
            .addQueryParameter("type", parts[0])
            .addQueryParameter("id", parts[1])
            .apply {
                parts.getOrNull(2)?.let { addQueryParameter("s", it) }
                parts.getOrNull(3)?.let { addQueryParameter("episode", it) }
            }
            .build()
            .toString()
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split('/').filter { it.isNotEmpty() }
        val type = parts[0]
        val id = parts[1]
        val season = parts.getOrNull(2)
        val number = parts.getOrNull(3)

        // The Rumble id is optional: a catalog failure must not hide the Blakite hoster.
        val path = if (season == null) "/$type/$id" else "/$type/$id/$season"
        val title = try {
            findTitle(path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            catalog.firstOrNull { it.path == path }
        }
        val rid = if (number == null) title?.entry?.rid else title?.info?.rid?.get(number)

        val streamQuery = if (season == null || number == null) "tmdbId=$id" else "tmdbId=$id&id=$season-$number"

        return buildList {
            rid?.let { add(Hoster(hosterName = HOSTER_RUMBLE, internalData = it)) }
            add(Hoster(hosterName = HOSTER_BLAKITE, internalData = streamQuery))
        }
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = when (hoster.hosterName) {
        HOSTER_RUMBLE -> getRumbleVideos(hoster.internalData)
        else -> getBlakiteVideos(hoster.internalData)
    }

    private suspend fun getBlakiteVideos(query: String): List<Video> {
        val response = client.get("$API_URL/api/get.php?$query", CacheControl.FORCE_NETWORK).parseAs<StreamResponse>()
        val data = response.data?.takeIf { response.success }
            ?: throw Exception(response.error ?: "Episode not found")
        val dataId = data.dataId ?: throw Exception("Episode not found")
        val isHls = data.format.equals("M3U8", ignoreCase = true)

        val qualities = if (isHls) {
            RANGE_REGEX.findAll(data.ranges.orEmpty())
                .mapNotNull { match ->
                    val height = match.groupValues[2].toInt()
                    QUALITY_CODES[height]?.let { code -> Triple(height, code, match.groupValues[1]) }
                }
                .distinctBy { it.first }
                .toList()
        } else {
            QUALITY_CODES.entries.take(data.qid ?: QUALITY_CODES.size).map { Triple(it.key, it.value, null) }
        }

        return qualities.map { (height, code, range) ->
            val videoUrl = if (range != null) {
                "$CDN_URL$dataId.$code.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl&r_range=$range"
            } else {
                "$CDN_URL$dataId.$code.mp4"
            }
            Video(
                videoUrl = videoUrl,
                videoTitle = "${height}p",
                resolution = height,
                headers = headers,
            )
        }
    }

    private suspend fun getRumbleVideos(rid: String): List<Video> {
        val json = client.get("$RUMBLE_EMBED_URL$rid", CacheControl.FORCE_NETWORK).parseAs<JsonElement>()
        val files = (json as? JsonObject)?.parseAs<RumbleVideo>()?.ua
            ?: throw Exception("Video not found on Rumble")
        val streams = files.tar ?: files.mp4 ?: return emptyList()
        return streams.map { (quality, file) ->
            Video(
                videoUrl = file.url,
                videoTitle = "${quality}p",
                resolution = quality.toIntOrNull(),
                bitrate = file.meta?.bitrate?.times(1000),
                headers = headers,
            )
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle == quality }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    // =============================== Utils ================================

    private fun String.normalize() = Normalizer.normalize(this, Normalizer.Form.NFD).lowercase().replace(NON_ALPHANUMERIC_REGEX, "")

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }

    companion object {
        private const val API_HOST = "blakiteapi.xyz"
        private const val API_URL = "https://$API_HOST"
        private const val CATALOG_URL = "$API_URL/api/getAllAnime.php"
        private const val CDN_URL = "https://hugh.cdn.rumble.cloud/video/"
        private const val RUMBLE_EMBED_URL = "https://rumble.com/embedJS/u3/?ifr=0&dref=rumble.com&request=video&ver=2&v="
        private const val WATCH_PATH = "/2026/11/streaming.html"

        private const val HOSTER_RUMBLE = "Rumble"
        private const val HOSTER_BLAKITE = "Blakite"

        private const val PAGE_SIZE = 24
        private const val CATALOG_TTL = 10 * 60 * 1000L

        private val QUALITY_CODES = linkedMapOf(240 to "oaa", 360 to "baa", 480 to "caa", 720 to "gaa", 1080 to "haa")
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p", "240p")

        private val LANGUAGES = mapOf(
            "ORG" to "Hindi Dubbed (Official)",
            "Fandub" to "Hindi Fan Dubbed",
        )

        private val RANGE_REGEX = Regex("""(\d+-\d+)\s*\(\s*(\d+)\s*p\s*\)""", RegexOption.IGNORE_CASE)
        private val LANGUAGE_SUFFIX_REGEX = Regex("""\s*\([^()]*\)$""")
        private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private fun parseStatus(status: String?): Int = when (status?.lowercase()) {
            "ongoing" -> SAnime.ONGOING
            "completed", "released" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }
}
