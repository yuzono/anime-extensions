package eu.kanade.tachiyomi.animeextension.en.fboxtv

import androidx.preference.PreferenceScreen
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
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
abstract class Fboxtv :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(pageUrl(page, "top-imdb"))

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(filterUrl(page, AnimeFilterList()))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getListing(filterUrl(page, filters))

        // Same slug as the site's own search form: quotes dropped, words joined with dashes.
        val slug = query.replace(QUOTES_REGEX, "").trim().replace(WHITESPACE_REGEX, "-").lowercase()
        if (slug.isEmpty()) return AnimesPage(emptyList(), false)
        return getListing(pageUrl(page, "search", slug))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Filters are ignored when using text search"),
        Filters.TypeFilter(),
        Filters.QualityFilter(),
        Filters.YearFilter(),
        Filters.CountryFilter(),
        Filters.GenreFilter(),
    )

    private fun filterUrl(page: Int, filters: AnimeFilterList): HttpUrl {
        val genres = filters.firstInstanceOrNull<Filters.GenreFilter>()?.included().orEmpty()
        return pageUrl(page, "filter").newBuilder()
            .setQueryParameter("type", filters.firstInstanceOrNull<Filters.TypeFilter>()?.toUriPart() ?: "all")
            .setQueryParameter("quality", filters.firstInstanceOrNull<Filters.QualityFilter>()?.toUriPart() ?: "all")
            .setQueryParameter("release_year", filters.firstInstanceOrNull<Filters.YearFilter>()?.toUriPart() ?: "all")
            .setQueryParameter("genre", genres.joinToString("-").ifEmpty { "all" })
            .setQueryParameter("country", filters.firstInstanceOrNull<Filters.CountryFilter>()?.toUriPart() ?: "all")
            .build()
    }

    private fun pageUrl(page: Int, vararg segments: String): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .apply { segments.forEach(::addPathSegment) }
        .addQueryParameter("page", page.toString())
        .build()

    private suspend fun getListing(url: HttpUrl): AnimesPage {
        val document = fetchDocument(url)
        val animes = document.select("div.film_list-wrap div.flw-item").mapNotNull { it.toSAnime() }
        val hasNextPage = document.selectFirst("ul.pagination a.page-link[title=Next]") != null
        return AnimesPage(animes, hasNextPage)
    }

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

    // Listing posters go through an image proxy that shrinks them; load the TMDB image directly.
    private fun Element.posterUrl(): String? {
        val src = absUrl("data-src").ifEmpty { absUrl("src") }.toHttpUrlOrNull() ?: return null
        return src.queryParameter("url")?.takeIf { src.host == IMAGE_PROXY_HOST } ?: src.toString()
    }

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
        val elements = selectFirst("div.elements")
        fun links(path: String) = elements?.select("a[href*=/$path/]")?.joinToString { it.text() }?.ifEmpty { null }

        val synopsis = selectFirst("div.description")?.text()
        val rating = selectFirst("button.btn-imdb")?.text()?.substringAfter("IMDB:")?.trim()
        val quality = selectFirst("button.btn-quality")?.text()
        val released = selectFirst("span[data-field=released-value]")?.text()
        val duration = selectFirst("span[data-field=duration-value]")?.text()
        val countries = links("country")

        return SAnime.create().apply {
            url = anime.url
            title = selectFirst("h2.heading-name a")?.text()?.ifEmpty { null } ?: anime.title
            thumbnail_url = selectFirst("div.dp-i-c-poster img")?.let { img ->
                img.absUrl("data-show-poster").ifEmpty { img.posterUrl() }
            } ?: anime.thumbnail_url
            genre = links("genre")
            author = links("production")
            artist = links("cast")
            // The site has no airing state: only a movie is known to be complete.
            status = if (anime.url.isMovie()) SAnime.COMPLETED else SAnime.UNKNOWN
            update_strategy = if (anime.url.isMovie()) AnimeUpdateStrategy.ONLY_FETCH_ONCE else AnimeUpdateStrategy.ALWAYS_UPDATE
            description = buildString {
                if (!synopsis.isNullOrEmpty()) append(synopsis).append("\n\n")
                if (!rating.isNullOrEmpty()) append("IMDb: ").append(rating).append('\n')
                if (!quality.isNullOrEmpty()) append("Quality: ").append(quality).append('\n')
                if (!released.isNullOrEmpty()) append("Released: ").append(released).append('\n')
                if (!duration.isNullOrEmpty()) append("Duration: ").append(duration).append('\n')
                if (countries != null) append("Country: ").append(countries).append('\n')
            }.trim()
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    // The site's season and episode ids only exist in its AJAX endpoints, so an episode's url is
    // the show's path plus its season and episode numbers ("/tv/<slug>#season=1&ep=2"); the ids
    // are looked up again when the episode is played. A movie's only episode uses the movie path.
    private suspend fun Document.toEpisodes(anime: SAnime): List<SEpisode> {
        if (anime.url.isMovie()) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                    date_upload = DATE_FORMAT.tryParse(selectFirst("span[data-field=released-value]")?.text())
                },
            )
        }

        val showId = selectFirst("div.detail_page-watch")?.attr("data-id")?.ifEmpty { null }
            ?: throw Exception("Show id not found")
        val seasons = getSeasons(showId)
        val episodes = seasons.parallelMap { season ->
            getSeasonEpisodes(season.id).map { episode -> season to episode }
        }.flatten()

        val multiSeason = seasons.size > 1
        val occurrences = mutableMapOf<Pair<Int, Int>, Int>()
        return episodes.mapIndexed { index, (season, episode) ->
            // A repeated season/episode number gets its position among the repeats, so urls stay unique.
            val key = season.number to episode.number
            val occurrence = (occurrences[key] ?: 0) + 1
            occurrences[key] = occurrence
            SEpisode.create().apply {
                url = buildString {
                    append(anime.url).append("#season=").append(season.number).append("&ep=").append(episode.number)
                    if (occurrence > 1) append("&n=").append(occurrence)
                }
                name = buildString {
                    append(if (multiSeason) "S${season.number}E${episode.number}" else "Episode ${episode.number}")
                    if (episode.title.isNotEmpty()) append(": ").append(episode.title)
                }
                episode_number = if (multiSeason) (index + 1).toFloat() else episode.number.toFloat()
            }
        }.reversed()
    }

    private class Season(val number: Int, val id: String)

    private class Episode(val number: Int, val title: String, val id: String)

    private suspend fun getSeasons(showId: String): List<Season> = fetchDocument("$baseUrl/ajax/season/list/$showId")
        .select("a.ss-item[data-id]")
        .mapIndexed { index, item ->
            val number = SEASON_NUMBER_REGEX.find(item.text())?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
            Season(number, item.attr("data-id"))
        }

    private suspend fun getSeasonEpisodes(seasonId: String): List<Episode> = fetchDocument("$baseUrl/ajax/season/episodes/$seasonId")
        .select("a.eps-item[data-id]")
        .mapIndexed { index, item ->
            val label = item.attr("title").ifEmpty { item.text() }
            val match = EPISODE_LABEL_REGEX.find(label)
            Episode(
                number = match?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1),
                title = match?.groupValues?.get(2)?.trim() ?: label,
                id = item.attr("data-id"),
            )
        }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        // A show's path ends with its id: /tv/<title>-<id>.
        val showId = url.pathSegments.last().substringAfterLast('-')

        val serversUrl = if (url.encodedPath.isMovie()) {
            "$baseUrl/ajax/episode/list/$showId"
        } else {
            val anchor = url.fragment.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            val seasonNumber = anchor["season"]?.toIntOrNull() ?: throw Exception("Invalid episode url")
            val episodeNumber = anchor["ep"]?.toIntOrNull() ?: throw Exception("Invalid episode url")
            val occurrence = anchor["n"]?.toIntOrNull() ?: 1
            val episodeId = getSeasons(showId).filter { it.number == seasonNumber }
                .flatMap { getSeasonEpisodes(it.id) }
                .filter { it.number == episodeNumber }
                .getOrNull(occurrence - 1)?.id
                ?: throw Exception("S${seasonNumber}E$episodeNumber is no longer on the site")
            "$baseUrl/ajax/episode/servers/$episodeId"
        }

        val excluded = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()).orEmpty()
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return fetchDocument(serversUrl).select("a.link-item[data-id]")
            .map { item ->
                val name = item.selectFirst("span")?.text()?.ifEmpty { null }
                    ?: item.attr("title").removePrefix("Server ")
                Hoster(hosterUrl = "$baseUrl/ajax/episode/sources/${item.attr("data-id")}", hosterName = name)
            }
            .filterNot { hoster -> excluded.any { it.equals(hoster.hosterName, ignoreCase = true) } }
            .sortedByDescending { it.hosterName.equals(preferred, ignoreCase = true) }
    }

    // Every server is a third-party JavaScript player that builds its stream URL at runtime, so
    // the stream is captured from a WebView, which blocks this thread while it waits.
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val embedUrl = client.get(hoster.hosterUrl, headers, CacheControl.FORCE_NETWORK)
            .parseAs<SourceLinkDto>().link
            .takeIf { it.toHttpUrlOrNull() != null }
            ?: return emptyList()
        val embedHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        return withContext(Dispatchers.IO) {
            universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = hoster.hosterName)
        }.parallelMap { it.seekable() }.sortVideos()
    }

    // The app's FFmpeg can't seek in fMP4 (EXT-X-MAP) HLS, so such playlists are played as DASH over loopback.
    private suspend fun Video.seekable(): Video {
        val url = videoUrl.toHttpUrlOrNull()?.takeIf { it.encodedPath.endsWith(".m3u8") } ?: return this
        val videoHeaders = headers ?: this@Fboxtv.headers
        val isFmp4 = try {
            client.get(url, videoHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                .use { it.isSuccessful && "#EXT-X-MAP:" in it.body.string() }
        } catch (e: IOException) {
            false
        }
        return if (isFmp4) copy(videoUrl = HlsDashServer.register(client, videoHeaders, videoUrl, null)) else this
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================ Utilities ===============================

    private suspend fun fetchDocument(url: String): Document = fetchDocument(url.toHttpUrl())

    private suspend fun fetchDocument(url: HttpUrl): Document = client.get(url, headers, CacheControl.FORCE_NETWORK).use { it.asJsoup() }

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
        private const val IMAGE_PROXY_HOST = "wsrv.nl"

        private val SERVERS = listOf("UpCloud", "VixCloud", "AKCloud", "MegaCloud", "PrimeSrc", "VidLove")

        private val QUOTES_REGEX = Regex("""['"]+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val SEASON_NUMBER_REGEX = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val EPISODE_LABEL_REGEX = Regex("""^Eps\s*(\d+)\s*:?(.*)$""", RegexOption.IGNORE_CASE)
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "UpCloud"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
    }
}
