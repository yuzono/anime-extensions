package eu.kanade.tachiyomi.animeextension.en.vidbox

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.universalextractor.UniversalExtractor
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.decodeHex
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Vidbox :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val vidrockHeaders by lazy {
        super.headersBuilder()
            .set("Referer", "$VIDROCK_URL/")
            .set("Origin", VIDROCK_URL)
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    // The catalog is TMDB's, read with the key the site's own pages use
    private fun tmdbUrl(path: String) = "$TMDB_API/$path".toHttpUrl().newBuilder()
        .addQueryParameter("api_key", TMDB_KEY)

    private suspend fun tmdbPage(url: HttpUrl, defaultType: String): AnimesPage {
        val data = client.get(url, headers).parseAs<TmdbPage>()
        return AnimesPage(
            animes = data.results.mapNotNull { it.toSAnime(defaultType) },
            hasNextPage = data.page < minOf(data.totalPages, TMDB_MAX_PAGE),
        )
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = tmdbUrl("trending/all/day")
            .addQueryParameter("page", page.toString())
            .build()
        return tmdbPage(url, MOVIE)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = tmdbUrl("discover/$MOVIE")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("include_adult", "false")
            .addQueryParameter("sort_by", "primary_release_date.desc")
            .addQueryParameter("primary_release_date.lte", today())
            .addQueryParameter("vote_count.gte", "10")
            .build()
        return tmdbPage(url, MOVIE)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        siteUrlEntry(query)?.let { return AnimesPage(listOf(it), false) }

        if (query.isNotBlank()) {
            val url = tmdbUrl("search/multi")
                .addQueryParameter("query", query)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("include_adult", "false")
                .build()
            return tmdbPage(url, MOVIE)
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: MOVIE
        val dateField = if (type == MOVIE) "primary_release_date" else "first_air_date"
        val url = tmdbUrl("discover/$type").apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("include_adult", "false")
            // TMDB rejects a repeated parameter, so the vote floor is added once at the end
            var minVotes = 0
            when (filters.firstInstanceOrNull<SortFilter>()?.toUriPart()) {
                "rating" -> {
                    addQueryParameter("sort_by", "vote_average.desc")
                    minVotes = 200
                }
                "newest" -> {
                    addQueryParameter("sort_by", "$dateField.desc")
                    addQueryParameter("$dateField.lte", today())
                    minVotes = 10
                }
                "votes" -> addQueryParameter("sort_by", "vote_count.desc")
                else -> addQueryParameter("sort_by", "popularity.desc")
            }
            val genres = if (type == MOVIE) {
                filters.firstInstanceOrNull<MovieGenreFilter>()?.selected
            } else {
                filters.firstInstanceOrNull<TvGenreFilter>()?.selected
            }
            if (!genres.isNullOrEmpty()) addQueryParameter("with_genres", genres.joinToString(","))
            filters.firstInstanceOrNull<YearFilter>()?.state?.trim()?.takeIf { YEAR_REGEX.matches(it) }?.let {
                addQueryParameter(if (type == MOVIE) "primary_release_year" else "first_air_date_year", it)
            }
            filters.firstInstanceOrNull<RatingFilter>()?.toUriPart()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("vote_average.gte", it)
                minVotes = maxOf(minVotes, 50)
            }
            if (minVotes > 0) addQueryParameter("vote_count.gte", minVotes.toString())
        }.build()
        return tmdbPage(url, type)
    }

    // Links to the site's title and watch pages, opened from a browser or pasted into the search
    private suspend fun siteUrlEntry(query: String): SAnime? {
        val url = query.trim().toHttpUrlOrNull() ?: return null
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host.removePrefix("www.")) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }.let { if (it.firstOrNull() == "watch") it.drop(1) else it }
        val type = segments.getOrNull(0)?.takeIf { it == MOVIE || it == TV }
        val id = segments.getOrNull(1)?.takeIf { ID_REGEX.matches(it) }
        if (type == null || id == null) throw Exception("Unsupported url")
        return fetchAnimeUpdate(SAnime.create().apply { this.url = "/$type/$id" }, emptyList(), fetchDetails = true, fetchEpisodes = false)
            .anime.apply { initialized = true }
    }

    override fun getFilterList() = vidboxFilters()

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val (type, id) = entryOf(anime.url)
        if (type == MOVIE) {
            val details = if (fetchDetails) {
                val url = tmdbUrl("$MOVIE/$id").addQueryParameter("append_to_response", "credits").build()
                client.get(url, headers).parseAs<MovieDetails>().toSAnime(anime.url)
            } else {
                anime
            }
            val movieEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        url = "/watch/$MOVIE/$id"
                        name = "Movie"
                        episode_number = 1F
                    },
                )
            } else {
                episodes
            }
            return SAnimeUpdate(details, movieEpisodes)
        }

        val show = client.get(tmdbUrl("$TV/$id").build(), headers).parseAs<TvDetails>()
        return SAnimeUpdate(
            anime = if (fetchDetails) show.toSAnime(anime.url) else anime,
            episodes = if (fetchEpisodes) fetchTvEpisodes(id, show) else episodes,
        )
    }

    private suspend fun fetchTvEpisodes(id: String, show: TvDetails): List<SEpisode> {
        // Specials (season 0) are listed only for shows that have nothing else
        val seasons = show.seasons.filter { it.episodeCount > 0 }
            .let { all -> all.filter { it.seasonNumber > 0 }.ifEmpty { all } }
            .sortedBy { it.seasonNumber }
        val semaphore = Semaphore(SEASON_REQUESTS)
        val seasonEpisodes = coroutineScope {
            seasons.map { season ->
                async {
                    semaphore.withPermit {
                        client.get(tmdbUrl("$TV/$id/season/${season.seasonNumber}").build(), headers)
                            .parseAs<SeasonDetails>().episodes
                    }
                }
            }.awaitAll()
        }.flatten()

        val dateFormat = dateFormat()
        val now = System.currentTimeMillis()
        val dated = seasonEpisodes.map { it to dateFormat.tryParse(it.airDate) }
        // Undated episodes after the last aired one are announced but not scheduled yet
        val lastAired = dated.indexOfLast { (_, date) -> date in 1..now }
        val anyDated = dated.any { (_, date) -> date > 0 }
        return dated
            .filterIndexed { index, (_, date) -> if (date == 0L) !anyDated || index < lastAired else date <= now }
            .mapIndexed { index, (episode, date) ->
                SEpisode.create().apply {
                    url = "/watch/$TV/$id?s=${episode.seasonNumber}&e=${episode.episodeNumber}"
                    val title = episode.name?.takeIf { it.isNotBlank() && it != "Episode ${episode.episodeNumber}" }
                    name = "S${episode.seasonNumber} E${episode.episodeNumber}" + (title?.let { " - $it" } ?: "")
                    episode_number = (index + 1).toFloat()
                    date_upload = date
                    scanlator = "Season ${episode.seasonNumber}"
                    summary = episode.overview?.takeIf { it.isNotBlank() }
                    preview_url = episode.previewUrl
                }
            }
            .reversed()
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val (type, id) = entryOf(anime.url)
        val page = tmdbPage(tmdbUrl("$type/$id/recommendations").build(), type)
        return listOf(Related("Recommendations", page.animes))
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val media = mediaOf(episode.url)
        val (servers, subtitles) = coroutineScope {
            val servers = async { orEmpty { fetchVidrockServers(media) } }
            val subtitles = async { orEmpty { fetchSubtitles(media) } }
            servers.await() to subtitles.await()
        }

        val vidrockHosters = servers.map { (name, url) ->
            Hoster(
                hosterUrl = url,
                hosterName = name,
                internalData = HosterData(VIDROCK, subtitles).toJsonString(),
            )
        }
        val embedHosters = EMBEDS.map { embed ->
            Hoster(
                hosterUrl = embed.url(media),
                hosterName = embed.name,
                internalData = HosterData(EMBED, subtitles).toJsonString(),
            )
        }

        val sorted = (vidrockHosters + embedHosters).sortHosters()
        // Embeds are sniffed in a WebView, so they only run before being picked when the player would have nothing else
        val eagerEmbeds = when {
            vidrockHosters.isEmpty() -> sorted.take(EAGER_EMBEDS)
            sorted.first() in embedHosters -> listOf(sorted.first())
            else -> emptyList()
        }
        return sorted.map { hoster ->
            if (hoster in embedHosters && eagerEmbeds.none { it === hoster }) {
                Hoster(hosterUrl = hoster.hosterUrl, hosterName = hoster.hosterName, internalData = hoster.internalData, lazy = true)
            } else {
                hoster
            }
        }
    }

    private suspend fun fetchVidrockServers(media: Media): List<Pair<String, String>> {
        val servers = client.get("$VIDROCK_URL/api/${media.path}", vidrockHeaders, CacheControl.FORCE_NETWORK)
            .parseAs<Map<String, VidrockServer?>>()
        val decrypted = servers.mapNotNull { (name, server) ->
            if (server == null || server.url.isEmpty()) return@mapNotNull null
            val url = decryptVidrock(server.url)?.takeIf { it.toHttpUrlOrNull() != null } ?: return@mapNotNull null
            val language = server.language.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            "Vidrock $name$language" to url
        }
        return coroutineScope {
            decrypted.map { server -> async { server.takeIf { hasVideo(it.second) } } }.awaitAll().filterNotNull()
        }
    }

    // Some servers answer with a dead playlist, or with a tiny placeholder image for every segment, which plays as a blank stream
    private suspend fun hasVideo(url: String): Boolean {
        if (".m3u8" !in url) return true
        return try {
            var playlistUrl = url.toHttpUrl()
            var playlist = readPlaylist(playlistUrl) ?: return false
            if ("#EXT-X-STREAM-INF" in playlist) {
                playlistUrl = playlistUrl.resolve(playlistUris(playlist).firstOrNull() ?: return false) ?: return false
                playlist = readPlaylist(playlistUrl) ?: return false
            }
            val segment = playlistUrl.resolve(playlistUris(playlist).lastOrNull() ?: return false) ?: return false
            val probeHeaders = vidrockHeaders.newBuilder().set("Range", "bytes=0-${SEGMENT_PROBE_BYTES - 1}").build()
            client.get(segment, probeHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
                it.isSuccessful && it.body.source().request(MIN_SEGMENT_BYTES)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun readPlaylist(url: HttpUrl): String? = client.get(url, vidrockHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
        if (it.isSuccessful) it.body.string().trimStart('\uFEFF').takeIf { text -> text.startsWith("#EXTM3U") } else null
    }

    private fun playlistUris(playlist: String) = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()

    private suspend fun fetchSubtitles(media: Media): List<SubtitleDto> = client.get("$SUBTITLE_URL/${media.path}", vidrockHeaders)
        .parseAs<List<SubtitleDto>>()
        .filter { !it.file.isNullOrBlank() }
        .distinctBy { it.file }

    private fun decryptVidrock(data: String): String? = try {
        val bytes = Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(VIDROCK_KEY, "AES"), GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val subtitles = data.subtitles.map { Track(it.file!!, it.label?.takeIf { label -> label.isNotBlank() } ?: "Subtitle") }
        val videos = if (data.kind == VIDROCK) {
            vidrockVideos(hoster, subtitles)
        } else {
            withContext(Dispatchers.IO) {
                universalExtractor.videosFromUrl(hoster.hosterUrl, headers, prefix = hoster.hosterName)
            }.map { it.copy(subtitleTracks = (it.subtitleTracks + subtitles).distinctBy { track -> track.url }) }
        }
        return videos.sortVideos()
    }

    private suspend fun vidrockVideos(hoster: Hoster, subtitles: List<Track>): List<Video> {
        val url = hoster.hosterUrl
        // Single-quality playlists name their quality only in the path, e.g. /720/index.m3u8
        val pathQuality = QUALITY_PATH_REGEX.find(url)?.groupValues?.get(1)?.let { "${it}p" }
        if (".m3u8" !in url) {
            return listOf(Video(videoUrl = url, videoTitle = "${hoster.hosterName} - ${pathQuality ?: "Direct"}", headers = vidrockHeaders, subtitleTracks = subtitles))
        }
        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(
                playlistUrl = url,
                referer = "$VIDROCK_URL/",
                masterHeaders = vidrockHeaders,
                videoHeaders = vidrockHeaders,
                videoNameGen = { quality -> "${hoster.hosterName} - ${if (quality == "Video") pathQuality ?: quality else quality}" },
                subtitleList = subtitles,
            )
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName == server || it.hosterName.startsWith("$server ") }
                .thenByDescending { it.hosterName.contains("($language)") },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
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
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Preferred audio language",
            summary = "Vidrock servers in this language are listed first\n%s",
            entries = LANGUAGES,
            entryValues = LANGUAGES,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    private fun entryOf(url: String): Pair<String, String> {
        val segments = (baseUrl + url).toHttpUrl().pathSegments
        val type = segments.getOrNull(0)?.takeIf { it == MOVIE || it == TV } ?: throw Exception("Unsupported entry: $url")
        val id = segments.getOrNull(1)?.takeIf { ID_REGEX.matches(it) } ?: throw Exception("Unsupported entry: $url")
        return type to id
    }

    private fun mediaOf(episodeUrl: String): Media {
        val url = (baseUrl + episodeUrl).toHttpUrl()
        val segments = url.pathSegments
        val type = segments.getOrNull(1)?.takeIf { it == MOVIE || it == TV } ?: throw Exception("Unsupported episode: $episodeUrl")
        val id = segments.getOrNull(2)?.takeIf { ID_REGEX.matches(it) } ?: throw Exception("Unsupported episode: $episodeUrl")
        if (type == MOVIE) return Media(type, id)
        val season = url.queryParameter("s")?.toIntOrNull() ?: throw Exception("Unsupported episode: $episodeUrl")
        val episode = url.queryParameter("e")?.toIntOrNull() ?: throw Exception("Unsupported episode: $episodeUrl")
        return Media(type, id, season, episode)
    }

    private fun today() = dateFormat().format(Date())

    private fun dateFormat() = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private suspend fun <T> orEmpty(block: suspend () -> List<T>): List<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private class Media(val type: String, val id: String, val season: Int = 0, val episode: Int = 0) {
        val path get() = if (type == MOVIE) "$MOVIE/$id" else "$TV/$id/$season/$episode"
    }

    private class Embed(val name: String, private val movie: (String) -> String, private val tv: (String, Int, Int) -> String) {
        fun url(media: Media) = if (media.type == MOVIE) movie(media.id) else tv(media.id, media.season, media.episode)
    }

    companion object {
        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "ef311eb0b9b07b9c73e9fb0a732cc150"
        private const val TMDB_MAX_PAGE = 500
        private const val SEASON_REQUESTS = 4

        private const val VIDROCK_URL = "https://vidrock.net"
        private const val SUBTITLE_URL = "https://sub.vdrk.site/v2"
        private val VIDROCK_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f".decodeHex()

        private const val VIDROCK = "vidrock"
        private const val EMBED = "embed"
        private const val EAGER_EMBEDS = 3
        private const val SEGMENT_PROBE_BYTES = 2048
        private const val MIN_SEGMENT_BYTES = 1024L

        private val ID_REGEX = Regex("""\d+""")
        private val YEAR_REGEX = Regex("""\d{4}""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val QUALITY_PATH_REGEX = Regex("""/(\d{3,4})/[^/]*\.m3u8""")

        // The site's other servers, which only play inside their own pages, most reliable first.
        // VidFast and Vidy are left out: their streams are scrambled for any player but the site's own.
        private val EMBEDS = listOf(
            Embed("VidRift", { "https://embed.vidrift.net/embed/movie/$it?autoplay=true" }, { id, s, e -> "https://embed.vidrift.net/embed/tv/$id/$s/$e?autoplay=true" }),
            Embed("111Movies", { "https://111movies.net/movie/$it" }, { id, s, e -> "https://111movies.net/tv/$id/$s/$e" }),
            Embed("VidLink", { "https://vidlink.pro/movie/$it" }, { id, s, e -> "https://vidlink.pro/tv/$id/$s/$e" }),
            Embed("XPass", { "https://play.xpass.top/e/movie/$it" }, { id, s, e -> "https://play.xpass.top/e/tv/$id/$s/$e" }),
            Embed("VidNest", { "https://vidnest.fun/movie/$it" }, { id, s, e -> "https://vidnest.fun/tv/$id/$s/$e" }),
            Embed("Nxsha", { "https://nxsha.space/embed/movie/$it?lang=en&autoplay=true&sub=en" }, { id, s, e -> "https://nxsha.space/embed/tv/$id/$s/$e?lang=en&autoplay=true&sub=en" }),
            Embed("VidSrc", { "https://vidsrc.sh/embed/movie/$it?autoplay=1" }, { id, s, e -> "https://vidsrc.sh/embed/tv/$id/$s/$e?autoplay=1" }),
            Embed("VaPlayer", { "https://vaplayer.ru/embed/movie/$it?autoplay=true" }, { id, s, e -> "https://vaplayer.ru/embed/tv/$id/$s/$e?autoplay=true" }),
            Embed("YTHD", { "https://ythd.org/embed/$it" }, { id, s, e -> "https://ythd.org/embed/$id/$s-$e" }),
            Embed("2Embed", { "https://www.2embed.stream/embed/movie/$it" }, { id, s, e -> "https://www.2embed.stream/embed/tv/$id/$s/$e" }),
            Embed("CinemaOS", { "https://cinemaos.tech/player/$it" }, { id, s, e -> "https://cinemaos.tech/player/$id/$s/$e" }),
        )

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vidrock"
        private val SERVERS = listOf("Vidrock") + EMBEDS.map { it.name }

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "English"
        private val LANGUAGES = listOf("English", "Hindi", "Tamil", "Telugu", "Kannada", "Bengali")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")
    }
}
