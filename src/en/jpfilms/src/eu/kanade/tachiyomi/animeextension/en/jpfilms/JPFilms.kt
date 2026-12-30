package eu.kanade.tachiyomi.animeextension.en.jpfilms

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException

@Source
abstract class JPFilms :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val apiUrl get() = "$baseUrl/api/v2"

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4) { it.host == baseUrl.toHttpUrl().host }

    private val siteHeaders get() = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .build()

    private val videoHeaders get() = siteHeaders.newBuilder()
        .set("Origin", baseUrl)
        .build()

    private val originalTitle get() = preferences.getString(PREF_TITLE_STYLE_KEY, PREF_TITLE_STYLE_DEFAULT) == "original"

    // ============================== Listings ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage(moviesUrl(page).addQueryParameter("sort", "views").build())

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimesPage(moviesUrl(page).addQueryParameter("sort", "latest").build())

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.takeIf { it.host == baseUrl.toHttpUrl().host }?.let { url ->
            val slug = url.slugOrNull() ?: throw Exception("Unsupported url")
            val anime = fetchMovie(slug).toDetailedSAnime(originalTitle).apply { initialized = true }
            return AnimesPage(listOf(anime), false)
        }

        val url = moviesUrl(page).apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            filters.filterIsInstance<Filters.UriPartFilter>().forEach { filter ->
                val value = filter.toUriPart()
                if (value.isNotEmpty()) addQueryParameter(filter.parameter, value)
            }
            filters.firstInstanceOrNull<Filters.YearFilter>()?.state?.trim()
                ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                ?.let { addQueryParameter("year", it) }
        }.build()
        return fetchAnimesPage(url)
    }

    override fun getFilterList() = Filters.getFilterList()

    private fun moviesUrl(page: Int) = "$apiUrl/movies".toHttpUrl().newBuilder()
        .addQueryParameter("limit", PAGE_SIZE.toString())
        .addQueryParameter("page", page.toString())

    private suspend fun fetchAnimesPage(url: HttpUrl): AnimesPage {
        val dto = client.get(url, siteHeaders).parseAs<MoviesPageDto>()
        val animes = dto.items.orEmpty().map { it.toSAnime(originalTitle) }
        return AnimesPage(animes, animes.isNotEmpty() && dto.page < dto.totalPages)
    }

    /** `/watch/<slug>` or `/<slug>`, the site's watch and detail pages. Some slugs contain percent signs. */
    private fun HttpUrl.slugOrNull(): String? {
        val segments = encodedPathSegments.filter(String::isNotEmpty)
        return when {
            segments.size == 2 && segments[0] == "watch" -> segments[1]
            segments.size == 1 && segments[0] !in RESERVED_PATHS -> segments[0]
            else -> null
        }
    }

    // ============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val movie = if (fetchDetails || fetchEpisodes) fetchMovie(anime.slug) else null
        return SAnimeUpdate(
            anime = movie?.takeIf { fetchDetails }?.toDetailedSAnime(originalTitle) ?: anime,
            episodes = movie?.takeIf { fetchEpisodes }?.let(::episodeList) ?: episodes,
        )
    }

    private suspend fun fetchMovie(slug: String): MovieDto {
        val url = "$apiUrl/movies".toHttpUrl().newBuilder().addPathSegment(slug).build()
        return client.get(url, siteHeaders, ensureSuccess = false).use { response ->
            when {
                response.isSuccessful -> response.parseAs<MovieDto>()
                response.code == 404 -> throw IOException("Title not found, it may have been removed or renamed")
                else -> throw IOException("HTTP error ${response.code}")
            }
        }
    }

    // Library entries from jp-films.com kept the WordPress permalink, whose last segment is the slug
    private val SAnime.slug get() = url.trimEnd('/').substringAfterLast('/')

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val related = fetchMovie(anime.slug).relatedList.map { it.toSAnime(originalTitle) }
        return if (related.isEmpty()) emptyList() else listOf(Related("Related films", related))
    }

    // ============================== Episodes ==============================

    /**
     * The site lists episodes per "server". A series uses one server per season, whatever the
     * server is called and even when its episodes all say season 1. A film's servers are mirrors
     * of the same parts, which become hosters of one episode.
     */
    private fun episodeGroups(movie: MovieDto): List<EpisodeGroup> {
        val servers = movie.serverList.filter { it.episodeList.isNotEmpty() }
        if (!movie.isMovie || servers.size == 1) {
            return servers.flatMap { server ->
                val seasonName = server.name.takeIf { servers.size > 1 }
                server.episodeList.map { EpisodeGroup(it, listOf(MAIN_SERVER to it), seasonName) }
            }
        }
        // Keyed by season, number and occurrence, so two parts sharing a number on one server stay apart
        val groups = linkedMapOf<Triple<Int, Int, Int>, MutableList<Pair<String, EpisodeDto>>>()
        servers.forEach { server ->
            val occurrences = mutableMapOf<Pair<Int, Int>, Int>()
            server.episodeList.forEach { episode ->
                val position = episode.seasonNumber to episode.episodeNumber
                val occurrence = (occurrences[position] ?: 0) + 1
                occurrences[position] = occurrence
                groups.getOrPut(Triple(episode.seasonNumber, episode.episodeNumber, occurrence)) { mutableListOf() }
                    .add(server.name to episode)
            }
        }
        return groups.values.map { EpisodeGroup(it.first().second, it, seasonName = null) }
    }

    private class EpisodeGroup(
        val episode: EpisodeDto,
        val mirrors: List<Pair<String, EpisodeDto>>,
        val seasonName: String?,
    )

    private fun episodeList(movie: MovieDto): List<SEpisode> {
        val groups = episodeGroups(movie)
        // Seasons restart their numbering, so number a multi-season series across the whole list
        val running = groups.any { it.seasonName != null }
        return groups.mapIndexed { index, group ->
            SEpisode.create().apply {
                url = "/watch/${movie.slug}?ep=${group.episode.id}"
                name = when {
                    movie.isMovie && groups.size == 1 -> "Movie"
                    group.seasonName != null -> "${group.seasonName} - ${group.episode.name}"
                    else -> group.episode.name
                }
                episode_number = if (running) index + 1f else group.episode.episodeNumber.toFloat()
            }
        }.reversed()
    }

    override fun getEpisodeUrl(episode: SEpisode): String = baseUrl + episode.url.substringBefore('?')

    // ============================== Hosters ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        val slug = url.slugOrNull()
        val id = url.queryParameter("ep")?.toIntOrNull()
        if (slug == null || id == null) throw Exception(REFRESH_MESSAGE)

        val movie = fetchMovie(slug)
        val group = episodeGroups(movie).firstOrNull { group -> group.mirrors.any { it.second.id == id } }
            ?: throw Exception(REFRESH_MESSAGE)
        return group.mirrors.mapNotNull { (server, mirror) ->
            val sourcesUrl = mirror.sourcesUrl ?: return@mapNotNull null
            Hoster(
                hosterUrl = getEpisodeUrl(episode),
                hosterName = server,
                internalData = HosterData(sourcesUrl, slug, movie.quality).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val url = data.sourcesUrl.toHttpUrl().newBuilder()
            .setQueryParameter("slug", data.slug)
            .build()
        val sources = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            when {
                response.isSuccessful -> response.parseAs<SourcesDto>()
                response.code == 404 -> throw IOException(response.parseAs<SourcesDto>().reason ?: "Episode not available")
                else -> throw IOException("HTTP error ${response.code}")
            }
        }
        val subtitles = sources.subs.orEmpty().mapNotNull { sub ->
            sub.url?.takeIf(String::isNotBlank)?.let { Track(it, sub.label ?: sub.lang ?: "Subtitle") }
        }
        val quality = data.quality?.takeIf(String::isNotBlank) ?: "Auto"
        return sources.sources.orEmpty().mapNotNull { source ->
            val file = source.file?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val isMp4 = source.type == "mp4" || MP4_REGEX.containsMatchIn(file)
            Video(
                videoUrl = playlistUrl(file),
                videoTitle = "${hoster.hosterName} - $quality",
                headers = videoHeaders,
                subtitleTracks = subtitles,
                // Segments are MPEG-TS files named .jpg
                mpvArgs = if (isMp4) emptyList() else listOf("demuxer-lavf-o" to "force_mpegts=1"),
                ffmpegStreamArgs = if (isMp4) emptyList() else listOf("force_mpegts" to "1"),
            )
        }
    }

    /** A stream folder serves its playlist as `index.m3u8`, or as `index.json` to non-Apple browsers. */
    private fun playlistUrl(file: String): String = when {
        file.substringBefore('?').endsWith("/index.json") -> file.replaceFirst("/index.json", "/index.m3u8")
        STREAM_EXTENSION_REGEX.containsMatchIn(file) -> file
        else -> file.trimEnd('/') + "/index.m3u8"
    }

    // ============================== Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TITLE_STYLE_KEY,
            default = PREF_TITLE_STYLE_DEFAULT,
            title = "Preferred title style",
            summary = "%s",
            entries = listOf("English", "Original"),
            entryValues = listOf("translated", "original"),
        )
    }

    companion object {
        private const val PAGE_SIZE = 24

        private const val MAIN_SERVER = "Main server"

        private const val REFRESH_MESSAGE = "Episode not found, refresh the episode list"

        private val MP4_REGEX = Regex("""\.mp4(\?|$)""", RegexOption.IGNORE_CASE)
        private val STREAM_EXTENSION_REGEX = Regex("""\.(m3u8|mp4)(\?|$)""", RegexOption.IGNORE_CASE)

        private val RESERVED_PATHS = setOf(
            "watch", "movies", "tv-series", "search", "top", "genre", "country", "year", "tag", "actor", "director", "contact", "favorites",
        )

        private const val PREF_TITLE_STYLE_KEY = "preferred_title_style"
        private const val PREF_TITLE_STYLE_DEFAULT = "translated"
    }
}
