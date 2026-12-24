package eu.kanade.tachiyomi.animeextension.en.movies2watch

import androidx.preference.PreferenceScreen
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.head
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Movies2watch :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().set("Referer", "$baseUrl/")

    private val ajaxHeaders by lazy { headers.newBuilder().set("X-Requested-With", "XMLHttpRequest").build() }

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================== Popular ===============================

    // The home page's trending movies and shows are the site's only popularity list, and have no further pages.
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = fetchDocument("$baseUrl/home/")
        val movies = document.select("#trending-movies .flw-item").mapNotNull { it.toSAnime() }
        val shows = document.select("#trending-tv .flw-item").mapNotNull { it.toSAnime() }
        val animes = (0 until maxOf(movies.size, shows.size)).flatMap { listOfNotNull(movies.getOrNull(it), shows.getOrNull(it)) }
        return AnimesPage(animes, false)
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // By date, a text search buries the title that was looked for under its latest namesakes.
        val defaultSort = if (query.isBlank()) "updated" else "rating"
        val url = "$baseUrl/filter.php".toHttpUrl().newBuilder().apply {
            addQueryParameter("type", filters.uriPart<Filters.TypeFilter>() ?: "all")
            addQueryParameter("keyword", query.trim())
            addQueryParameter("genre", filters.uriPart<Filters.GenreFilter>().orEmpty())
            addQueryParameter("country", filters.uriPart<Filters.CountryFilter>().orEmpty())
            addQueryParameter("year", filters.uriPart<Filters.YearFilter>().orEmpty())
            addQueryParameter("rating", filters.uriPart<Filters.RatingFilter>().orEmpty())
            addQueryParameter("sort", filters.uriPart<Filters.SortFilter>() ?: defaultSort)
            addQueryParameter("order", filters.uriPart<Filters.OrderFilter>() ?: "desc")
            addQueryParameter("page", page.toString())
        }.build()

        val document = fetchDocument(url)
        val animes = document.select("div.film_list-wrap div.flw-item").mapNotNull { it.toSAnime() }
        val hasNextPage = document.selectFirst("nav.m2w-filter-pagination a[aria-label=Next page]") != null
        return AnimesPage(animes, hasNextPage)
    }

    private inline fun <reified T : Filters.UriPartFilter> AnimeFilterList.uriPart(): String? = firstInstanceOrNull<T>()?.toUriPart()?.ifEmpty { null }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        Filters.TypeFilter(),
        Filters.GenreFilter(),
        Filters.CountryFilter(),
        Filters.YearFilter(),
        Filters.RatingFilter(),
        Filters.SortFilter(),
        Filters.OrderFilter(),
    )

    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst("h3.film-name a[href]") ?: return null
        val path = link.absUrl("href").toHttpUrlOrNull()?.encodedPath ?: return null
        return SAnime.create().apply {
            url = path
            title = link.attr("title").ifEmpty { link.text() }
            thumbnail_url = selectFirst("div.film-poster img")?.posterUrl()
            if (path.isMovie()) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    private fun Element.posterUrl(): String = absUrl("src").replace(POSTER_SIZE_REGEX, "/t/p/w500/")

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = fetchDocument(baseUrl + anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodes(anime) else episodes,
        )
    }

    private fun Document.toAnimeDetails(anime: SAnime): SAnime {
        val info = selectFirst("div.detail_page-infor")
        fun links(path: String) = info?.select("div.elements a[href*=/$path/]")?.joinToString { it.text() }?.ifEmpty { null }

        val synopsis = info?.selectFirst("div.description")?.text()
        val rating = info?.selectFirst("button.btn-warning")?.text()?.substringAfter("IMDB:")?.trim()
        val released = infoRow("Released")
        val duration = infoRow("Duration")
        val countries = links("country")
        val networks = links("network")

        return SAnime.create().apply {
            url = anime.url
            title = info?.selectFirst("h2.heading-name a")?.text()?.ifEmpty { null } ?: anime.title
            thumbnail_url = info?.selectFirst("div.film-poster img")?.posterUrl() ?: anime.thumbnail_url
            genre = links("genre")
            author = links("production")
            artist = links("actor")
            // The site has no airing state: only a movie is known to be complete.
            status = if (anime.url.isMovie()) SAnime.COMPLETED else SAnime.UNKNOWN
            update_strategy = if (anime.url.isMovie()) AnimeUpdateStrategy.ONLY_FETCH_ONCE else AnimeUpdateStrategy.ALWAYS_UPDATE
            description = buildString {
                if (!synopsis.isNullOrEmpty()) append(synopsis).append("\n\n")
                if (rating?.toFloatOrNull() != null) append("Rating: ").append(rating).append('\n')
                if (released != null) append("Released: ").append(released).append('\n')
                if (duration != null) append("Duration: ").append(duration).append('\n')
                if (countries != null) append("Country: ").append(countries).append('\n')
                if (networks != null) append("Network: ").append(networks).append('\n')
            }.trim()
            initialized = true
        }
    }

    private fun Document.infoRow(label: String): String? = selectFirst("div.elements div.row-line:has(span.type:contains($label))")?.ownText()?.ifEmpty { null }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = fetchDocument(baseUrl + anime.url)
            .select("section:has(h2.cat-heading:contains(You may also like)) div.flw-item")
            .mapNotNull { it.toSAnime() }
        return listOf(Related("You may also like", animes))
    }

    // ============================== Episodes ==============================

    private suspend fun Document.toEpisodes(anime: SAnime): List<SEpisode> {
        if (anime.url.isMovie()) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                    date_upload = DATE_FORMAT.tryParse(infoRow("Released"))
                },
            )
        }

        val episodes = select("a.ss-item[data-id]").parallelMap { season ->
            val url = "$baseUrl/ajax/ajax.php".toHttpUrl().newBuilder()
                .addQueryParameter("episode", season.attr("data-id"))
                .build()
            fetchDocument(url, ajaxHeaders).select("a.eps-item[href]")
        }.flatten()

        // An episode's path ends with its season and number: /series/<title>-<id>/1-2/.
        val multiSeason = episodes.mapNotNull { it.seasonAndNumber()?.first }.distinct().size > 1
        return episodes.mapIndexedNotNull { index, item ->
            val (season, number) = item.seasonAndNumber() ?: return@mapIndexedNotNull null
            val episodeTitle = item.attr("title").substringAfter(" - ", "").trim()
            SEpisode.create().apply {
                url = item.absUrl("href").toHttpUrl().encodedPath
                name = buildString {
                    append(if (multiSeason) "S${season}E$number" else "Episode $number")
                    if (episodeTitle.isNotEmpty() && episodeTitle != "Episode $number") append(": ").append(episodeTitle)
                }
                episode_number = if (multiSeason) (index + 1).toFloat() else number.toFloat()
            }
        }.reversed()
    }

    private fun Element.seasonAndNumber(): Pair<Int, Int>? = EPISODE_PATH_REGEX.find(absUrl("href"))?.destructured?.let { (season, number) -> season.toInt() to number.toInt() }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = fetchDocument(baseUrl + episode.url)
        val serversUrl = SERVERS_URL_REGEX.find(document.html())?.groupValues?.get(1) ?: throw Exception("Server list not found")
        val hosters = fetchDocument(serversUrl.toHttpUrl(), ajaxHeaders).select("a[data-srv][data-id]")
            .map { Hoster(hosterUrl = it.attr("data-id"), hosterName = it.attr("data-srv")) }

        val supported = hosters.filter { it.hosterName in SERVERS }
        if (supported.isEmpty() && hosters.isNotEmpty()) throw Exception("Only on unsupported servers: ${hosters.joinToString { it.hosterName }}")

        val excluded = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()).orEmpty()
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return supported.filterNot { it.hosterName in excluded }
            .sortedWith(compareByDescending<Hoster> { it.hosterName == preferred }.thenBy { SERVERS.indexOf(it.hosterName) })
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        // A link redirects to the player's current domain. The redirect isn't followed: its address is all that is needed
        // here, and the app waits for every server, so one slow player page would hold up the others.
        val embedUrl = noRedirectClient.head(hoster.hosterUrl, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { response -> response.header("Location")?.let(response.request.url::resolve) ?: response.request.url }
        val videos = if (hoster.hosterName == "Vidmoly") vidmolyVideos(embedUrl) else playerVideos(embedUrl, hoster.hosterName)
        return videos.sortVideos()
    }

    private suspend fun vidmolyVideos(embedUrl: HttpUrl): List<Video> {
        // A title Vidmoly doesn't have redirects to another player instead.
        if (!embedUrl.encodedPath.startsWith("/embed-")) return emptyList()

        val videos = vidMolyExtractor.videosFromUrl(embedUrl.toString())
        if (videos.isEmpty()) return emptyList()
        val subtitles = embedUrl.queryParameter("subget")?.toHttpUrlOrNull()
            ?.let { fetchSubtitles<SubtitleDto>(it, embedUrl) { subtitle -> subtitle.toTrack() } }
            .orEmpty()
        return videos.map { it.copy(subtitleTracks = it.subtitleTracks + subtitles) }
    }

    // Vidcore and Vidfast are the same JavaScript player, which builds its stream URL at runtime, so
    // the stream is captured from a WebView, which blocks this thread while it waits.
    private suspend fun playerVideos(embedUrl: HttpUrl, name: String): List<Video> {
        val videos = withContext(Dispatchers.IO) {
            // The extractor gives up after 10 seconds, which the player can need on its first load; then it is cached.
            (1..2).firstNotNullOfOrNull {
                ensureActive()
                universalExtractor.videosFromUrl(embedUrl.toString(), headers, prefix = name).ifEmpty { null }
            }.orEmpty()
        }
        if (videos.isEmpty()) return emptyList()

        // /movie/<id> or /tv/<id>/<season>/<episode>
        val segments = embedUrl.pathSegments
        val subtitlesUrl = embedUrl.newBuilder().encodedPath("/wyzie").query(null).apply {
            addQueryParameter("id", segments.getOrNull(1))
            segments.getOrNull(2)?.let { addQueryParameter("season", it) }
            segments.getOrNull(3)?.let { addQueryParameter("episode", it) }
        }.build()
        val subtitles = fetchSubtitles<WyzieSubtitleDto>(subtitlesUrl, embedUrl) { it.toTrack() }
        return videos.parallelMap {
            // The extractor names a video "<server> - <host>: <quality>", and here the host is the server again.
            it.seekable().copy(
                videoTitle = "$name - ${it.videoTitle.substringAfter(": ")}",
                subtitleTracks = it.subtitleTracks + subtitles,
            )
        }
    }

    // A video without subtitles is better than none, so a failure here is not an error.
    private suspend inline fun <reified T> fetchSubtitles(url: HttpUrl, referer: HttpUrl, toTrack: (T) -> Track): List<Track> = try {
        client.get(url, headers.newBuilder().set("Referer", referer.toString()).build()).parseAs<List<T>>().map(toTrack)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    // The app's FFmpeg can't seek in fMP4 (EXT-X-MAP) HLS, so such playlists are played as DASH over loopback.
    private suspend fun Video.seekable(): Video {
        val url = videoUrl.toHttpUrlOrNull()?.takeIf { it.encodedPath.endsWith(".m3u8") } ?: return this
        val videoHeaders = headers ?: this@Movies2watch.headers
        val isFmp4 = try {
            client.get(url, videoHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                .use { it.isSuccessful && "#EXT-X-MAP:" in it.body.string() }
        } catch (_: IOException) {
            false
        }
        return if (isFmp4) copy(videoUrl = HlsDashServer.register(client, videoHeaders, videoUrl, null)) else this
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { "${quality}p" in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================ Utilities ===============================

    private suspend fun fetchDocument(url: String): Document = fetchDocument(url.toHttpUrl(), headers)

    private suspend fun fetchDocument(url: HttpUrl, headers: Headers = this.headers): Document = client.get(url, headers, CacheControl.FORCE_NETWORK).use { it.asJsoup() }

    private fun String.isMovie() = startsWith("/movie/")

    // ============================ Preferences =============================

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
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            default = emptySet(),
            title = "Hide servers",
            summary = "Checked servers are hidden from the server list",
            entries = SERVERS,
            entryValues = SERVERS,
        )
    }

    companion object {
        // Left out: UpCloud asks for a human check before it plays, and no stream could be captured from Vidsrc.
        private val SERVERS = listOf("Vidmoly", "Vidcore", "Vidfast")

        private val SERVERS_URL_REGEX = Regex("""pl_url\s*=\s*['"]([^'"]+)['"]""")
        private val EPISODE_PATH_REGEX = Regex("""/(\d+)-(\d+)/?$""")
        private val POSTER_SIZE_REGEX = Regex("""/t/p/w\d+/""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Vidmoly"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
    }
}
