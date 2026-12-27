package eu.kanade.tachiyomi.animeextension.en.onetouchtv

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.parseHlsMasterPlaylist
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

@Source
abstract class OneTouchTV :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // The API answers 429 after a short burst of requests
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 3.seconds) { it.host == API_HOST }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getTitles("popular") {
        addQueryParameter("page", page.toString())
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val recents = getResult<HomeDto>(apiUrl("home")).recents
        return AnimesPage(recents.map { it.toSAnime() }, false)
    }

    // ============================== Search ================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.trim().toHttpUrlOrNull()?.let { url ->
            if (url.host == baseUrl.toHttpUrl().host) return searchByUrl(url)
        }

        if (query.isNotBlank()) {
            return getTitles("search") {
                addQueryParameter("keyword", query.trim())
                addQueryParameter("page", page.toString())
            }
        }

        return getTitles("filter") {
            filters.filterIsInstance<Filters.SelectFilter>().forEach { filter ->
                if (filter.selected.isNotEmpty()) addQueryParameter(filter.parameter, filter.selected)
            }
            filters.firstInstanceOrNull<Filters.YearFilter>()?.state?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("year", it) }
            filters.firstInstanceOrNull<Filters.GenreFilter>()?.selected?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("genre", it) }
            addQueryParameter("page", page.toString())
        }
    }

    private suspend fun searchByUrl(url: HttpUrl): AnimesPage {
        val id = url.pathSegments.getOrNull(1)
            ?.takeIf { it.isNotEmpty() && url.pathSegments.first() == "detail" }
            ?: throw Exception("Unsupported url")
        return AnimesPage(listOf(getDetail(id).toSAnime()), false)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    private suspend fun getTitles(path: String, query: HttpUrl.Builder.() -> Unit): AnimesPage {
        val url = apiUrl(path).newBuilder().apply(query).build()
        val titles = getResultOrNull<List<TitleDto>>(url).orEmpty()
        return AnimesPage(titles.map { it.toSAnime() }, titles.size >= PAGE_SIZE)
    }

    // ============================== Details ===============================

    // On Android the site sends visitors without this parameter to its app
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/detail/${anime.url}?web=true"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val detail = getDetail(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) detail.toSAnime() else anime,
            episodes = if (fetchEpisodes) detail.toSEpisodes() else episodes,
        )
    }

    private suspend fun getDetail(id: String): DetailDto = getResult(apiUrl("$id/detail"))

    // ============================== Episodes ==============================

    // The site's page wants the episode number, which its play id writes with a dash: 16.2 -> 16-2
    override fun getEpisodeUrl(episode: SEpisode): String {
        val (id, playId) = episode.url.split("/")
        return "$baseUrl/detail/$id/${playId.replace('-', '.')}?web=true"
    }

    // ============================ Hosters & Videos ========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (id, playId) = episode.url.split("/")
        // Stream urls are signed and expire
        val stream = getResultOrNull<StreamDto>(apiUrl("$id/episode/$playId"), CacheControl.FORCE_NETWORK)
            // Not an exception: Anikku's player would then replay the previous episode as this one
            ?: return emptyList()

        return stream.sources.orEmpty().map { source ->
            Hoster(
                hosterName = SERVER_NAMES[source.name] ?: source.name.replaceFirstChar { it.uppercase() },
                internalData = HosterData(source, stream.track.orEmpty()).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val source = data.source
        val subtitles = data.tracks.mapNotNull { track -> track.file?.let { Track(it, track.label) } }
        val streamHeaders = streamHeaders(source)

        val singleVideo = Video(
            videoUrl = source.url,
            videoTitle = hoster.hosterName,
            headers = streamHeaders,
            subtitleTracks = subtitles,
        )
        if (source.type != "hls") return listOf(singleVideo)

        val playlist = client.get(source.url, streamHeaders, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val variants = parseHlsMasterPlaylist(source.url, playlist) ?: return listOf(singleVideo)
        return variants.map { variant ->
            val height = variant.attributes["RESOLUTION"]?.substringAfter("x")?.toIntOrNull()
            Video(
                videoUrl = variant.url,
                videoTitle = listOfNotNull(hoster.hosterName, height?.let { "${it}p" }).joinToString(" - "),
                resolution = height,
                headers = streamHeaders,
                // The playlist lists the same subtitles again
                subtitleTracks = subtitles.ifEmpty { variant.subtitleTracks },
                audioTracks = variant.audioTracks,
            )
        }.sortVideos()
    }

    // The API sends the headers of a whole browser request: the servers only check these
    private fun streamHeaders(source: SourceDto): Headers = headersBuilder().apply {
        removeAll("Referer")
        source.headers?.forEach { (name, value) ->
            if (STREAM_HEADERS.any { it.equals(name, ignoreCase = true) }) set(name, value)
        }
    }.build()

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return sortedWith(
            // The best one up to the preferred quality, else the lowest one above it
            compareBy<Video> { (it.resolution ?: 0) > quality }
                .thenBy { abs((it.resolution ?: 0) - quality) },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    // ============================== Utilities =============================

    private fun apiUrl(path: String) = "https://$API_HOST/vod/$path".toHttpUrl()

    private suspend inline fun <reified T : Any> getResult(url: HttpUrl): T = getResultOrNull(url) ?: throw HttpException(404)

    /** The API answers 404 when it has nothing to list. Any other failure is thrown. */
    private suspend inline fun <reified T : Any> getResultOrNull(
        url: HttpUrl,
        cacheControl: CacheControl = API_CACHE_CONTROL,
    ): T? {
        val body = client.get(url, cacheControl, ensureSuccess = false).use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw HttpException(response.code)
            response.body.string()
        }
        val json = CryptoAES.decrypt(
            body.replace("-_.", "/").replace("-._", "/").replace("@", "+"),
            AES_KEY.toByteArray(),
            AES_KEY.take(16).toByteArray(),
        ).ifEmpty { throw Exception("Failed to decrypt the site's answer") }
        return json.parseAs<ResultDto<T>>().result
    }

    companion object {
        private const val API_HOST = "api3.devcorp.me"
        private const val AES_KEY = "im72charPasswordofdInitVectorStm"
        private const val PAGE_SIZE = 30
        private val API_CACHE_CONTROL = CacheControl.Builder().maxAge(10, TimeUnit.MINUTES).build()

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val STREAM_HEADERS = listOf("Cookie", "Origin", "Referer")

        private val SERVER_NAMES = mapOf(
            "loklok" to "Loklok",
            "moviebox" to "MovieBox",
            "myasiantv.es" to "MyAsianTV",
        )
    }
}
