package eu.kanade.tachiyomi.animeextension.en.bingr

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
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
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Bingr :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    /** The site's API lives on the `api.` subdomain of whichever domain it is served from. */
    private val apiUrl get() = "https://api.${baseUrl.toHttpUrl().host}/api"

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    private val siteHeaders get() = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .build()

    private val apiHeaders get() = siteHeaders.newBuilder()
        .set("Origin", baseUrl)
        .build()

    private val playlistUtils get() = PlaylistUtils(client, apiHeaders)

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage("$apiUrl/anime/trending?page=$page")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$apiUrl/anime/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("page", page.toString())
                .build()
        } else {
            "$apiUrl/anime/discover".toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                filters.filterIsInstance<Filters.UriPartFilter>().forEach { filter ->
                    val value = filter.toUriPart()
                    if (value.isNotEmpty()) addQueryParameter(filter.parameter, value)
                }
                filters.firstInstanceOrNull<Filters.YearFilter>()?.state?.trim()
                    ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                    ?.let { addQueryParameter("year", it) }
            }.build()
        }
        return fetchAnimesPage(url.toString())
    }

    private suspend fun fetchAnimesPage(url: String): AnimesPage = client.get(url, apiHeaders).parseAs<AnimePageDto>().toAnimesPage()

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Filters are ignored when searching by text"),
        Filters.SortFilter(),
        Filters.FormatFilter(),
        Filters.YearFilter(),
        Filters.GenreFilter(),
    )

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime = client.get("$apiUrl/anime/${anime.url}", apiHeaders).parseAs<AnimeDto>().toSAnime()

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        var season: Int? = null
        var lastAired: Int? = null
        for (chunk in 1..MAX_EPISODE_CHUNKS) {
            val dto = client.get("$apiUrl/anime/${anime.url}/episodes?chunk=$chunk", apiHeaders).parseAs<EpisodesDto>()
            val chunkSeason = season ?: dto.season ?: 1
            season = chunkSeason
            if (chunk == 1) lastAired = dto.lastAired
            dto.episodes.mapTo(episodes) { it.toSEpisode(anime.url, chunkSeason) }
            if (!dto.hasNextPage || dto.episodes.isEmpty()) break
        }
        return episodes
            .filter { ep -> lastAired.let { it == null || ep.episode_number <= it } }
            .sortedByDescending { it.episode_number }
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String = "$baseUrl/watch/anime/${episode.url}"

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode)
        val player = fetchWatchPage(episodeUrl).use { it.extractNextJs<PlayerDto>() }
            ?: throw Exception("Could not find the player on the episode page")
        val sources = Sealed.open(player.sealed).parseAs<SourcesDto>()
        val servers = sources.servers.ifEmpty { listOfNotNull(sources.provider) }

        return servers.map { server ->
            val sourcesUrl = "$baseUrl/api/sources".toHttpUrl().newBuilder().apply {
                player.media.toSourcesQuery(player.token, server.id).forEach { (name, value) -> addQueryParameter(name, value) }
            }.build()
            Hoster(
                hosterUrl = episodeUrl,
                hosterName = server.label,
                internalData = HosterData(
                    sourcesUrl = sourcesUrl.toString(),
                    sealed = player.sealed.takeIf { server.id == sources.provider?.id },
                ).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val sealed = data.sealed ?: fetchSources(data.sourcesUrl)
        val sources = Sealed.open(sealed).parseAs<SourcesDto>()
        return withContext(Dispatchers.IO) {
            sources.streams.flatMap { streamVideos(it, hoster.hosterName) }
        }
    }

    /** Requests another server's streams, retrying while the site answers with a server error, as its player does. */
    private suspend fun fetchSources(url: String): String {
        var response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        for (wait in SOURCES_RETRY_DELAYS) {
            if (response.code < 500) break
            response.close()
            delay(wait)
            response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        }
        response.use {
            if (!it.isSuccessful) throw IOException("HTTP error ${it.code}, reload the episode and retry")
            return it.body.string().trim()
        }
    }

    private fun streamVideos(stream: StreamDto, server: String): List<Video> {
        val subtitles = stream.subtitleTracks()
        if (stream.type == "hls" || ".m3u8" in stream.url) {
            val videos = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = stream.url,
                    referer = "$baseUrl/",
                    masterHeaders = apiHeaders,
                    videoHeaders = apiHeaders,
                    videoNameGen = { "$server - $it" },
                    subtitleList = subtitles,
                )
            }.getOrDefault(emptyList())
            if (videos.isNotEmpty()) return videos
        }
        return listOf(
            Video(
                videoUrl = stream.url,
                videoTitle = "$server - ${stream.quality ?: "Auto"}",
                headers = apiHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    /**
     * Fetches an episode's watch page. Watch pages are behind a Cloudflare check, which the app's
     * client passes with the cookies the WebView keeps once the check is completed there.
     */
    private suspend fun fetchWatchPage(url: String): Response {
        val response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.isSuccessful) return response
        response.close()
        if (response.code == 403) throw IOException(CHECK_MESSAGE)
        throw IOException("HTTP error ${response.code}")
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.equals(server, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val MAX_EPISODE_CHUNKS = 100

        private val SOURCES_RETRY_DELAYS = listOf(800.milliseconds, 2.seconds, 4.seconds)

        private const val CHECK_MESSAGE = "Open the anime in WebView, start an episode, reload that page and complete Bingr's check, then retry"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private const val PREF_SERVER_KEY = "preferred_server_label"
        private val SERVERS = listOf("Katana Sub", "Katana Dub", "Katana Multi", "Ronin", "Shogun", "Ninja", "Orbit Sub", "Orbit Dub")
        private const val PREF_SERVER_DEFAULT = "Katana Sub"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")
        private const val PREF_QUALITY_DEFAULT = "1080p"
    }
}
