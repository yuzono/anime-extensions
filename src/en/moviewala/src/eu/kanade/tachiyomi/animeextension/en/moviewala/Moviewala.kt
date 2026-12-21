package eu.kanade.tachiyomi.animeextension.en.moviewala

import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import java.util.Locale

@Source
abstract class Moviewala : AniSource() {

    override val supportsLatest = true

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // The player is embedded on the site's pages.
    private val playerHeaders: Headers
        get() = headersBuilder().set("Referer", "$baseUrl/").build()

    // ============================== Popular ===============================

    // The trending page is a single page: it ignores `page`.
    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing("$baseUrl/en/trends".toHttpUrl(), page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(listingUrl("browse", page), page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            // The search API answers with a single page.
            if (page > 1) return AnimesPage(emptyList(), false)
            val url = "$baseUrl/api/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("locale", "en")
                .addQueryParameter("limit", "24")
                .build()
            val animes = client.get(url).parseAs<SearchResponse>().hits
                .mapNotNull { it.toSAnime() }
                .distinctBy { it.url }
            return AnimesPage(animes, false)
        }

        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        val section = filters.firstInstanceOrNull<SectionFilter>()?.toUriPart() ?: "browse"
        val url = when {
            genre.isNotEmpty() -> listingUrl("categories/$genre", page)
            section != "browse" -> listingUrl(section, page)
            else -> listingUrl("browse", page).newBuilder().apply {
                filters.firstInstanceOrNull<YearFilter>()?.toUriPart()?.takeIf(String::isNotEmpty)
                    ?.let { addQueryParameter("year", it) }
                filters.firstInstanceOrNull<SortFilter>()?.toUriPart()?.takeIf(String::isNotEmpty)
                    ?.let { addQueryParameter("sort", it) }
            }.build()
        }
        return getListing(url, page)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private fun listingUrl(path: String, page: Int): HttpUrl = "$baseUrl/en/$path".toHttpUrl().newBuilder().apply {
        if (page > 1) addQueryParameter("page", page.toString())
    }.build()

    private suspend fun getListing(url: HttpUrl, page: Int): AnimesPage {
        val document = client.get(url).use { it.asJsoup() }
        val animes = document.select("a.group\\/card[href]").mapNotNull { card ->
            val link = card.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (link.pathSegments.getOrNull(1) !in TYPES) return@mapNotNull null
            // Upcoming cards hold the title in a div instead of an h3.
            val title = card.selectFirst("h3, div.line-clamp-2")?.text()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            SAnime.create().apply {
                this.url = link.encodedPath
                this.title = title
                // Entries without a poster show the site's logo, marked aria-hidden.
                thumbnail_url = card.selectFirst("img[src]:not([aria-hidden])")?.absUrl("src")
            }
        }.distinctBy { it.url }
        val hasNextPage = document.select("a[href*=page=]").any {
            it.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull() == page + 1
        }
        return AnimesPage(animes, hasNextPage)
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url).use { it.asJsoup() }
        // Upcoming titles have no player yet.
        val player = document.player()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnime(anime, released = player != null) else anime,
            episodes = if (fetchEpisodes) {
                player?.let { fetchEpisodes(anime.url, it) }.orEmpty()
            } else {
                episodes
            },
        )
    }

    private fun Document.toSAnime(anime: SAnime, released: Boolean): SAnime {
        val media = select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
            runCatching { script.data().parseAs<LdMedia>() }.getOrNull()
                ?.takeIf { it.type == "Movie" || it.type == "TVSeries" }
        }
        val heading = selectFirst("h1")
        // "(2022) — English Crime — Hindi Dubbed"
        val info = heading?.selectFirst("span")?.text()
        val isSeries = media?.type == "TVSeries" || anime.url.startsWith("/en/series/")

        return SAnime.create().apply {
            url = anime.url
            title = media?.name ?: heading?.ownText()?.takeIf(String::isNotEmpty) ?: anime.title
            thumbnail_url = media?.image ?: anime.thumbnail_url
            genre = media?.genre?.joinToString()?.takeIf(String::isNotEmpty)
            author = media?.directors?.distinct()?.joinToString()?.takeIf(String::isNotEmpty)
            description = buildString {
                media?.description?.let { append(it) }
                val extra = listOfNotNull(
                    info?.takeIf(String::isNotEmpty),
                    media?.datePublished?.let { "Released: $it" },
                    media?.aggregateRating?.ratingValue?.let { "Rating: $it/10" },
                )
                if (extra.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append(extra.joinToString("\n"))
                }
            }.takeIf(String::isNotEmpty)
            // A released movie never changes, but an upcoming one gets its episode once it's out.
            val finished = !isSeries && released
            status = if (finished) SAnime.COMPLETED else SAnime.UNKNOWN
            update_strategy = if (finished) AnimeUpdateStrategy.ONLY_FETCH_ONCE else AnimeUpdateStrategy.ALWAYS_UPDATE
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(animeUrl: String, player: Player): List<SEpisode> {
        if (!player.isSeries) {
            return listOf(
                SEpisode.create().apply {
                    url = animeUrl
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        val seasons = client.get(player.seriesUrl(), playerHeaders)
            .use { it.asJsoup() }
            .extractNextJs<SeriesPlayerDto>()
            ?.seasons
            .orEmpty()
        // Series the player has no catalog for only play from its fallback, which the site
        // offers for the episode in its player url.
        val numbers = if (seasons.isEmpty()) {
            listOf(player.defaultEpisode())
        } else {
            seasons
                .flatMap { season -> season.episodes.filter { it.isReady }.map { season.seasonNumber to it.episodeNumber } }
                .distinct()
                .sortedWith(compareBy({ it.first }, { it.second }))
        }

        return numbers.map { (season, episode) ->
            SEpisode.create().apply {
                url = episodeUrl(animeUrl, season, episode)
                name = "Season $season Episode $episode"
                episode_number = episode.toFloat()
            }
        }.reversed()
    }

    private fun episodeUrl(animeUrl: String, season: Int, episode: Int): String {
        val url = (baseUrl + animeUrl).toHttpUrl().newBuilder()
            // Replaces any season and episode a search link already carries.
            .setQueryParameter(SEASON_PARAM, season.toString())
            .setQueryParameter(EPISODE_PARAM, episode.toString())
            .build()
        return "${url.encodedPath}?${url.encodedQuery}"
    }

    // =============================== Videos ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = (baseUrl + episode.url).toHttpUrl()
        val pageUrl = episodeUrl.newBuilder()
            .removeAllQueryParameters(SEASON_PARAM)
            .removeAllQueryParameters(EPISODE_PARAM)
            .build()
        val player = client.get(pageUrl).use { it.asJsoup() }.player()
            ?: throw Exception("No player on this page")
        val isSeries = player.isSeries
        val (season, number) = if (isSeries) {
            val s = episodeUrl.queryParameter(SEASON_PARAM)?.toIntOrNull()
            val e = episodeUrl.queryParameter(EPISODE_PARAM)?.toIntOrNull()
            if (s != null && e != null) s to e else player.defaultEpisode()
        } else {
            0 to 0
        }

        val playerUrl = if (isSeries) player.seriesUrl() else player.url
        // Stream urls are signed and expire, so never take the player page from the cache.
        val playerPage = client.get(playerUrl, playerHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val playback = if (isSeries) {
            playerPage.extractNextJs<SeriesPlayerDto>()?.seasons
                ?.firstOrNull { it.seasonNumber == season }?.episodes
                ?.firstOrNull { it.episodeNumber == number }
                ?.let { ep -> ep.playback?.hls?.let { PlaybackDto(hls = it, subtitles = ep.subtitles) } }
        } else {
            playerPage.extractNextJs<MoviePlayerDto> { it is JsonObject && "playback" in it && "episode_number" !in it }
                ?.playback
        }

        val hls = playback?.hls
        val videos = if (!hls.isNullOrEmpty()) {
            hlsVideos(hls, playerUrl, playback?.subtitles.orEmpty().map { it.toTrack() })
        } else {
            fallbackVideos(player, playerUrl, season, number)
        }
        return listOf(Hoster(hosterName = "Ultrashow", videoList = videos))
    }

    private suspend fun fallbackVideos(player: Player, playerUrl: HttpUrl, season: Int, episode: Int): List<Video> {
        val isSeries = player.isSeries
        val url = playerUrl.newBuilder()
            .encodedPath("/api/fallback")
            .query(null)
            .addQueryParameter("tmdb", player.tmdbId.toString())
            .addQueryParameter("type", if (isSeries) "tv" else "movie")
            .apply {
                if (isSeries) {
                    addQueryParameter("se", season.toString())
                    addQueryParameter("ep", episode.toString())
                }
            }
            .addQueryParameter("hevc", "0")
            .build()
        val response = client.get(url, playerHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        val body = runCatching { response.parseAs<FallbackResponse>() }.getOrNull()
        if (body?.code == "NOT_RELEASED") throw Exception("This title isn't released yet")
        val playback = body?.data?.playback ?: return emptyList()
        return when {
            !playback.hls.isNullOrEmpty() -> hlsVideos(playback.hls, playerUrl, emptyList())
            !playback.file.isNullOrEmpty() -> listOf(Video(videoUrl = playback.file, videoTitle = "Video", headers = headers))
            else -> emptyList()
        }
    }

    private suspend fun hlsVideos(playlistUrl: String, playerUrl: HttpUrl, subtitles: List<Track>): List<Video> {
        val videos = withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                referer = "${playerUrl.scheme}://${playerUrl.host}/",
                subtitleList = subtitles,
            )
        }
        return videos.withAudioLanguages(playlistUrl)
    }

    // The player names its audio renditions "audio_N", so label them by their language instead.
    private suspend fun List<Video>.withAudioLanguages(playlistUrl: String): List<Video> {
        if (none { video -> video.audioTracks.any { GENERIC_AUDIO_REGEX.matches(it.lang) } }) return this
        // Only labels: the videos play without them.
        val master = try {
            client.get(playlistUrl, headers, CacheControl.FORCE_NETWORK).use { it.body.string() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return this
        }
        val languages = master.lineSequence()
            .map(String::trim)
            .filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }
            .mapNotNull { line ->
                val attributes = HLS_ATTRIBUTE_REGEX.findAll(line).associate { it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] } }
                // Resolved as the playlist helper does, so it matches the track urls.
                val uri = attributes["URI"]?.let { resolveHlsUri(it, playlistUrl) } ?: return@mapNotNull null
                val language = attributes["LANGUAGE"]
                    ?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }
                    ?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                uri to language
            }
            .toList()
        if (languages.isEmpty()) return this
        return map { video ->
            video.copy(
                audioTracks = video.audioTracks.map { track ->
                    if (!GENERIC_AUDIO_REGEX.matches(track.lang)) return@map track
                    languages.firstOrNull { (uri, _) -> track.url == uri }
                        ?.let { (_, language) -> track.copy(lang = language) }
                        ?: track
                },
            )
        }
    }

    // ============================= Utilities ==============================

    private fun resolveHlsUri(uri: String, playlistUrl: String): String? = when {
        uri.startsWith("https://", ignoreCase = true) || uri.startsWith("http://", ignoreCase = true) -> uri
        else -> playlistUrl.toHttpUrlOrNull()?.resolve(uri)?.toString()
    }

    private class Player(val url: HttpUrl, val tmdbId: Long, val isSeries: Boolean)

    // Upcoming titles have a null player url.
    private fun Document.player(): Player? {
        val props = extractNextJs<PageProps> { it is JsonObject && "playerUrl" in it && "tmdbId" in it && "contentType" in it }
            ?: return null
        val url = props.playerUrl?.toHttpUrlOrNull() ?: return null
        val tmdbId = props.tmdbId ?: return null
        return Player(url, tmdbId, props.contentType == "tv")
    }

    // The player lists every season when it gets no season and episode.
    private fun Player.seriesUrl(): HttpUrl = url.newBuilder()
        .removeAllQueryParameters("s")
        .removeAllQueryParameters("e")
        .build()

    private fun Player.defaultEpisode(): Pair<Int, Int> = (url.queryParameter("s")?.toIntOrNull() ?: 1) to (url.queryParameter("e")?.toIntOrNull() ?: 1)

    private fun SubtitleDto.toTrack(): Track {
        val label = language?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }
            ?.takeIf(String::isNotEmpty)
            ?: language
            ?: "Subtitle"
        return Track(url, label)
    }

    companion object {
        private val TYPES = setOf("movies", "series")
        private val GENERIC_AUDIO_REGEX = Regex("""audio_\d+""")
        private val HLS_ATTRIBUTE_REGEX = Regex("""([A-Z0-9-]+)=(?:"([^"]*)"|([^,]*))""")
        private const val SEASON_PARAM = "s"
        private const val EPISODE_PARAM = "e"
    }
}
