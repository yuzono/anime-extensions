package eu.kanade.tachiyomi.animeextension.all.castletv

import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

@Source
abstract class CastleTv :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val segmentInterceptor = SegmentInterceptor()

    override val streamInterceptors = listOf(segmentInterceptor)

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = released(catalogue().first().titles()).toPage(page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val titles = catalogue().flatMap { it.titles() }
        return released(titles).sortedByDescending { it.publishTime }.toPage(page)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return browse(page, filters)

        val url = apiUrl("film-api/v1.1.0/movie/searchByKeyword")
            .addQueryParameter("mode", "1")
            .addQueryParameter("keyword", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("size", "30")
        filters.firstInstanceOrNull<GenreFilter>()?.selected?.let { url.addQueryParameter("tagId", it) }

        val result = request<SearchDto>(url.build())
        return AnimesPage(result.rows.map { it.toSAnime() }, page < result.pages)
    }

    private suspend fun browse(page: Int, filters: AnimeFilterList): AnimesPage {
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.selected ?: return getPopularAnime(page)
        val section = catalogue().first { it.locationId == category.locationId }

        var titles = if (category.rowId == null) {
            released(section.titles())
        } else {
            // Announced titles stay: only the "Upcoming" rows have them, and nothing else
            section.rows.firstOrNull { it.id == category.rowId }?.titles.orEmpty()
        }
        filters.firstInstanceOrNull<LanguageFilter>()?.selected?.let { language ->
            titles = titles.filter { language in it.languages }
        }
        filters.firstInstanceOrNull<YearFilter>()?.selected?.let { years ->
            titles = titles.filter { it.isIn(years) }
        }
        filters.firstInstanceOrNull<SortFilter>()?.selected?.let { titles = titles.sortedWith(it) }
        return titles.toPage(page)
    }

    // ============================= Catalogue ==============================

    private class Section(val name: String, val locationId: Int, val rows: List<RowDto>) {
        fun titles() = rows.flatMap { it.titles }
    }

    private val catalogueMutex = Mutex()

    @Volatile
    private var catalogue: List<Section>? = null
    private var catalogueTime = 0L

    /** Every title the app's tabs list. The API has no paging inside a row, so it is kept for a while. */
    private suspend fun catalogue(): List<Section> = catalogueMutex.withLock {
        val now = System.currentTimeMillis()
        catalogue?.takeIf { now - catalogueTime in 0 until CATALOGUE_MAX_AGE }
            ?: SECTIONS.parallelMap { (name, locationId) ->
                val url = apiUrl("film-api/v0.1/category/home")
                    .addQueryParameter("mode", "1")
                    .addQueryParameter("locationId", locationId.toString())
                    .addQueryParameter("page", "1")
                    .addQueryParameter("size", "100")
                    .build()
                Section(name, locationId, request<SectionDto>(url).rows.filter { it.titles.isNotEmpty() })
            }.also {
                catalogue = it
                catalogueTime = now
            }
    }

    /** Leaves out the announced titles, which have no videos yet. */
    private fun released(titles: List<ContentDto>): List<ContentDto> {
        val now = System.currentTimeMillis()
        return titles.filter { it.publishTime <= now }
    }

    private fun List<ContentDto>.toPage(page: Int): AnimesPage {
        val pages = filter { it.redirectId != null }.distinctBy { it.redirectId }.chunked(PAGE_SIZE)
        return AnimesPage(pages.getOrNull(page - 1).orEmpty().map { it.toSAnime() }, page < pages.size)
    }

    // =========================== Anime Details ============================

    // There is no website to open, only the app
    override fun getAnimeUrl(anime: SAnime): String = baseUrl

    override fun getEpisodeUrl(episode: SEpisode): String = baseUrl

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val movie = fetchMovie(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) movie.toSAnime() else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(movie) else episodes,
        )
    }

    private suspend fun fetchMovie(id: String): MovieDto {
        val url = apiUrl("film-api/v1.9.9/movie").addQueryParameter("movieId", id).build()
        return request(url)
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(movie: MovieDto): List<SEpisode> {
        val seasons = movie.seasons.orEmpty().sortedBy { it.number }
        val episodes = if (seasons.size > 1) {
            // A season that fails to load fails the whole list: leaving it out would remove its episodes from the library
            seasons.parallelMap { season ->
                val seasonMovie = if (season.movieId == movie.id) movie else fetchMovie(season.movieId.toString())
                seasonMovie.toEpisodes(season.number)
            }.flatten()
        } else {
            movie.toEpisodes(season = null)
        }
        return episodes
            .onEachIndexed { index, episode -> episode.episode_number = index + 1F }
            .reversed()
    }

    private fun MovieDto.toEpisodes(season: Int?) = episodes.orEmpty()
        .sortedBy { it.number }
        .map { it.toSEpisode(this, season) }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (movieId, episodeId) = episode.url.split("/")
        val details = fetchMovie(movieId).episodes.orEmpty().firstOrNull { it.id.toString() == episodeId }
            ?: throw IOException("This episode is no longer on Castle TV")
        val resolutions = details.videos.orEmpty().map { it.resolution }.ifEmpty { QUALITIES.keys.toList() }

        fun hoster(name: String, languageId: Int?) = Hoster(
            hosterName = name,
            internalData = HosterData(movieId, episodeId, languageId, resolutions).toJsonString(),
        )

        // Languages are either audio tracks of the main video or have a video of their own
        val (separate, main) = details.tracks.orEmpty()
            .partition { it.existIndividualVideo == true && it.languageId != null }
        return buildList {
            if (main.isNotEmpty() || separate.isEmpty()) {
                add(hoster(main.joinToString { it.name }.ifEmpty { "Castle TV" }, null))
            }
            separate.forEach { add(hoster(it.name, it.languageId)) }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        if (language.isEmpty()) return this
        return sortedByDescending { language in it.hosterName.split(", ") }
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val results = data.resolutions.parallelMap { resolution ->
            runCatching { fetchVideo(data, resolution)?.let { resolution to it } }
        }
        val videos = results.mapNotNull { it.getOrNull() }
        if (videos.isEmpty()) results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        return videos
            // Titles with a single file return it for every quality, each time from any of the CDNs
            .groupBy { (_, video) -> video.videoUrl!!.substringBefore("?").substringAfter("://").substringAfter("/").replace(CDN_IN_PATH, "") }
            .values
            .map { sameFile ->
                val (requested, video) = sameFile.first()
                val resolution = video.videos?.singleOrNull()?.resolution ?: requested.takeIf { sameFile.size == 1 }
                video.toVideo(HEIGHT_IN_PATH.find(video.videoUrl!!)?.groupValues?.get(1)?.toInt() ?: resolution?.let(QUALITIES::get))
            }
    }

    private suspend fun fetchVideo(data: HosterData, resolution: Int): VideoDto? {
        val body = VideoRequestDto(
            clientType = CLIENT_TYPE,
            androidVersion = "13",
            apkSignKey = APK_SIGN_KEY,
            packageName = PACKAGE_NAME,
            movieId = data.movieId,
            episodeId = data.episodeId,
            languageId = data.languageId?.toString(),
            resolution = resolution.toString(),
        ).toJsonRequestBody()
        val url = apiUrl("film-api/v2.0.1/movie/getVideo2").build()
        return decrypt(client.post(url, headers, body).bodyString()).parseData<VideoDto>()
            .takeIf { !it.videoUrl.isNullOrBlank() && it.permissionDenied != true }
    }

    private fun VideoDto.toVideo(height: Int?): Video {
        segmentInterceptor.addPlaylist(videoUrl!!)
        val quality = height?.let { "${it}p" } ?: "Video"
        return Video(
            videoUrl = videoUrl,
            videoTitle = if (isPreview == true) "$quality (members only, short preview)" else quality,
            resolution = height,
            headers = headers,
            subtitleTracks = subtitleTracks,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return sortedWith(
            compareByDescending<Video> { it.resolution == quality }.thenByDescending { it.resolution ?: 0 },
        )
    }

    // ================================ API =================================

    private fun apiUrl(path: String): HttpUrl.Builder = "$baseUrl/$path".toHttpUrl().newBuilder()
        .addQueryParameter("channel", "IndiaA")
        .addQueryParameter("clientType", CLIENT_TYPE)
        .addQueryParameter("lang", "en-US")
        .addQueryParameter("packageName", PACKAGE_NAME)

    private suspend inline fun <reified T> request(url: HttpUrl): T = decrypt(client.get(url).bodyString()).parseData()

    private inline fun <reified T> String.parseData(): T {
        val response = parseAs<ApiResponse<T>>()
        return response.data?.takeIf { response.code == 200 }
            ?: throw IOException("Castle TV: ${response.msg ?: "error ${response.code}"}")
    }

    private val keyMutex = Mutex()
    private var securityKey: ByteArray? = null

    private suspend fun decrypt(encrypted: String): String {
        val key = keyMutex.withLock { securityKey ?: fetchSecurityKey() }
        return CryptoAES.decrypt(encrypted, key, key).ifEmpty {
            // The server may have changed the key
            val newKey = keyMutex.withLock {
                if (key === securityKey) fetchSecurityKey(CacheControl.FORCE_NETWORK) else securityKey!!
            }
            CryptoAES.decrypt(encrypted, newKey, newKey)
        }.ifEmpty { throw IOException("Can't read Castle TV's answer") }
    }

    private suspend fun fetchSecurityKey(cacheControl: CacheControl = CacheControl.Builder().build()): ByteArray {
        val key = client.get(apiUrl("v0.1/system/getSecurityKey/1").build(), cacheControl = cacheControl)
            .bodyString()
            .parseData<String>()
        return (Base64.decode(key, Base64.DEFAULT) + KEY_SUFFIX.toByteArray())
            .copyOf(16)
            .also { securityKey = it }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList {
        val sections = SECTIONS.map { (name, locationId) -> name to Category(locationId) }
        val rows = catalogue.orEmpty().flatMap { section ->
            section.rows.filterNot { it.isBanner }.map { row ->
                "${section.name}: ${row.name.trim()}" to Category(section.locationId, row.id)
            }
        }
        val filters = mutableListOf<AnimeFilter<*>>(
            AnimeFilter.Header("With search text, only the genre is used"),
            GenreFilter(),
            AnimeFilter.Separator(),
            AnimeFilter.Header("Without search text, the genre is ignored"),
        )
        if (rows.isEmpty()) filters += AnimeFilter.Header("Press 'Reset' to load more categories")
        filters += listOf(CategoryFilter(sections + rows), LanguageFilter(), YearFilter(), SortFilter())
        return AnimeFilterList(filters)
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Preferred audio",
            summary = "%s",
            entries = listOf("Castle TV's default") + LANGUAGES,
            entryValues = listOf(PREF_LANGUAGE_DEFAULT) + LANGUAGES,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES.values.map { "${it}p" },
            entryValues = QUALITIES.values.map { it.toString() },
        )
    }

    companion object {
        private val SECTIONS = listOf("Home" to 1001, "TV Shows" to 1002, "Movies" to 1003, "Anime" to 1069)
        private const val PAGE_SIZE = 50
        private const val CATALOGUE_MAX_AGE = 10 * 60 * 1000L

        // What the Android TV app sends
        private const val CLIENT_TYPE = "1"
        private const val PACKAGE_NAME = "com.gxnet.castle.indiatv"
        private const val APK_SIGN_KEY = "17c6e44afc6b4c627fecdd30c27db7ad97cda41f728b74160ad55377dc4c7078"
        private const val KEY_SUFFIX = "T!BgJB"

        /** The API's quality ids and their heights. */
        private val QUALITIES = linkedMapOf(3 to 1080, 2 to 720, 1 to 480)
        private val HEIGHT_IN_PATH = Regex("""[/_](360|480|720|1080)(?:ts|p)?/""")
        private val CDN_IN_PATH = Regex("""_\d+(?=\.m3u8$)""")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = ""
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "720"
    }
}
