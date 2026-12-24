package eu.kanade.tachiyomi.animeextension.en.anigato

import android.util.Log
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Anigato :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val streamInterceptor = AnigatoStreamInterceptor { baseUrl.toHttpUrl().host }

    override val streamInterceptors = listOf(streamInterceptor)

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds) {
        it.host == baseUrl.toHttpUrl().host
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json, text/plain, */*")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Site", "same-origin")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchFeed("popular", page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchFeed("recent", page)

    private suspend fun fetchFeed(kind: String, page: Int): AnimesPage {
        val url = "$baseUrl/api/catalog/feed".toHttpUrl().newBuilder()
            .addQueryParameter("kind", kind)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .build()
        return client.get(url).parseAs<CatalogResponseDto>().toAnimesPage(titlePref())
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val sort = filters.firstInstanceOrNull<Filters.SortFilter>()?.toUriPart()
            ?.takeIf { it.isNotEmpty() } ?: "POPULARITY_DESC"
        val format = filters.firstInstanceOrNull<Filters.FormatFilter>()?.toUriPart().orEmpty()
        val status = filters.firstInstanceOrNull<Filters.StatusFilter>()?.toUriPart().orEmpty()
        val season = filters.firstInstanceOrNull<Filters.SeasonFilter>()?.toUriPart().orEmpty()
        val year = filters.firstInstanceOrNull<Filters.YearFilter>()?.state?.trim().orEmpty()
        val genres = filters.firstInstanceOrNull<Filters.GenreFilter>()?.getIncluded().orEmpty()

        val url = "$baseUrl/api/catalog/search".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            if (genres.isNotEmpty()) addQueryParameter("genres", genres.joinToString(","))
            if (season.isNotEmpty()) addQueryParameter("season", season)
            if (year.isNotEmpty()) addQueryParameter("year", year)
            if (format.isNotEmpty()) addQueryParameter("format", format)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
            addQueryParameter("perPage", PER_PAGE.toString())
        }.build()

        return client.get(url).parseAs<CatalogResponseDto>().toAnimesPage(titlePref())
    }

    override fun getFilterList(): AnimeFilterList = Filters.build()

    // ==================== Anime Details & Episodes ========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val id = anime.url.substringAfterLast('/')
        val newEpisodes = if (fetchEpisodes) async { fetchEpisodes(id, anime.title) } else null
        // Episodes need the details too, which tell the ones that have aired
        val details = if (fetchDetails || fetchEpisodes) fetchMedia(id) else null

        SAnimeUpdate(
            anime = if (fetchDetails && details != null) details.toSAnime(titlePref()) else anime,
            episodes = if (newEpisodes != null && details != null) {
                newEpisodes.await()
                    .ifEmpty { numberedEpisodes(details.episodes ?: 0) }
                    .filter { details.hasAired(it) }
                    .map { it.toSEpisode(id) }
                    .reversed()
            } else {
                episodes
            },
        )
    }

    private suspend fun fetchMedia(id: String): AnimeMediaDto = client.get("$baseUrl/api/catalog/anime/$id").parseAs()

    private suspend fun fetchEpisodes(id: String, title: String): List<EpisodeDto> {
        val url = "$baseUrl/api/episodes/$id".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .build()
        return client.get(url).parseAs<EpisodesResponseDto>().episodes.orEmpty()
    }

    /** For titles the site lists no episodes for, only how many there are. */
    private fun numberedEpisodes(count: Int): List<EpisodeDto> = (1..count).map { EpisodeDto(number = it.toFloat()) }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (id, number) = episode.url.split('/').takeLast(2)
        // The title a source is matched by; not kept in the url, since it follows the title preference
        val title = fetchMedia(id).title?.pick(PREF_TITLE_DEFAULT).orEmpty()

        val audioPref = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val modes = when (audioPref) {
            "sub" -> listOf("sub")
            "dub" -> listOf("dub")
            "dub_first" -> listOf("dub", "sub")
            else -> listOf("sub", "dub")
        }

        val watches = linkedMapOf<String, WatchResponseDto>()
        var lastError: IOException? = null
        for (mode in modes) {
            try {
                watches[mode] = fetchWatch(id, number, title, mode)
            } catch (e: IOException) {
                lastError = e
                if (e is WatchRefusedException) break
            }
        }

        // The site answers before it has asked all servers, and its player comes back for the rest after a while
        val incomplete = if (lastError is WatchRefusedException) {
            emptyList()
        } else {
            watches.filterValues { it.loadingMore == true }.keys.toList()
        }
        if (incomplete.isNotEmpty()) {
            delay(MORE_SERVERS_DELAY)
            for (mode in incomplete) {
                try {
                    watches[mode] = fetchWatch(id, number, title, mode).withMissingFrom(watches.getValue(mode))
                } catch (e: IOException) {
                    Log.w("Anigato", "No more $mode servers", e)
                    lastError = e
                    break
                }
            }
        }

        val grouped = linkedMapOf<String, MutableList<HosterStreamData>>()
        for ((mode, watchDto) in watches) {
            for (stream in watchDto.streams.orEmpty()) {
                val rawUrl = stream.url?.takeIf { it.isNotBlank() } ?: continue
                val absUrl = toAbsoluteUrl(rawUrl)
                val serverLabel = stream.displayName
                grouped.getOrPut(serverLabel.lowercase()) { mutableListOf() }.add(
                    HosterStreamData(
                        displayName = serverLabel,
                        audio = mode.uppercase(),
                        url = absUrl,
                        subtitles = stream.subtitles.orEmpty(),
                    ),
                )
            }
        }

        if (grouped.isEmpty()) {
            throw lastError ?: IOException("Anigato: no streams for this episode")
        }

        return grouped.values.map { entries ->
            Hoster(
                hosterName = entries.first().displayName,
                internalData = HosterData(streams = entries).toJsonString(),
            )
        }
    }

    private suspend fun fetchWatch(id: String, number: String, title: String, mode: String): WatchResponseDto {
        val watchUrl = "$baseUrl/api/watch/$id/$mode/$number".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("fast", "0")
            .build()

        val response = client.get(watchUrl, cacheControl = CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.isSuccessful) return response.parseAs()

        val message = runCatching { response.bodyString().parseAs<WatchErrorDto>().message }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Anigato watch API returned HTTP ${response.code}"
        throw if (response.code == 403 || response.code == 429) WatchRefusedException(message) else IOException(message)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val data = hoster.internalData.parseAs<HosterData>()
        val includeMachineSubs = preferences.getBoolean(PREF_MACHINE_SUBS_KEY, false)
        val allVideos = mutableListOf<Video>()

        for (entry in data.streams) {
            if (entry.url.isBlank()) continue

            val tracks = entry.subtitles
                .filter { includeMachineSubs || it.machine != true }
                .mapNotNull { sub ->
                    val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Track(toAbsoluteUrl(subUrl), sub.trackName())
                }

            val audioPrefix = entry.audio.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
            try {
                val videos = playlistUtils.extractFromHls(
                    playlistUrl = entry.url,
                    referer = "$baseUrl/",
                    masterHeaders = headers,
                    videoHeaders = headers,
                    subtitleList = tracks,
                    videoNameGen = { quality -> audioPrefix + quality.replace(BOGUS_BITRATE_REGEX, "") },
                )
                allVideos += videos.mapNotNull { if (entry.audio == "DUB") it.withDubs() else it.withOriginalAudio() }
            } catch (e: IOException) {
                Log.e("Anigato", "Failed to load ${entry.displayName} ${entry.audio}", e)
            }
        }

        allVideos.sortVideos()
    }

    private fun Track.isOriginalAudio(): Boolean = lang in ORIGINAL_AUDIO_NAMES

    /** Sub servers can have dub tracks as well, which the player would pick for being in English. */
    private fun Video.withOriginalAudio(): Video = withAudio(audioTracks.filter { it.isOriginalAudio() }.ifEmpty { audioTracks })

    /** Null without a dub: titles that have none can still list dub servers, which only have the original audio. */
    private fun Video.withDubs(): Video? {
        if (audioTracks.isEmpty()) return this
        return audioTracks.filterNot { it.isOriginalAudio() }.takeIf { it.isNotEmpty() }?.let { withAudio(it) }
    }

    private fun Video.withAudio(tracks: List<Track>): Video = if (tracks.size == audioTracks.size) {
        this
    } else {
        Video(
            videoUrl = videoUrl,
            videoTitle = videoTitle,
            headers = headers,
            subtitleTracks = subtitleTracks,
            audioTracks = tracks,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val audioPref = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val preferDub = audioPref == "dub" || audioPref == "dub_first"

        return sortedWith(
            compareByDescending<Video> { video ->
                if (preferDub) {
                    video.videoTitle.startsWith("[DUB]")
                } else {
                    video.videoTitle.startsWith("[SUB]")
                }
            }.thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) },
        )
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred audio",
            entries = listOf("Sub & Dub (Sub first)", "Sub & Dub (Dub first)", "Sub only", "Dub only"),
            entryValues = listOf("both", "dub_first", "sub", "dub"),
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TITLE_KEY,
            title = "Preferred title language",
            entries = listOf("English", "Romaji", "Native"),
            entryValues = listOf("english", "romaji", "native"),
            default = PREF_TITLE_DEFAULT,
            summary = "%s",
        )
        screen.addSwitchPreference(
            key = PREF_MACHINE_SUBS_KEY,
            title = "Include machine-translated subtitles",
            summary = "Show auto-translated subtitle tracks in addition to human-authored ones",
            default = false,
        )
    }

    private fun titlePref(): String = preferences.getString(PREF_TITLE_KEY, PREF_TITLE_DEFAULT) ?: PREF_TITLE_DEFAULT

    private fun toAbsoluteUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$baseUrl$url"
        else -> "$baseUrl/$url"
    }

    /** The site turned the request down: asking again for the other audio would not help. */
    private class WatchRefusedException(message: String) : IOException(message)

    companion object {
        private const val PER_PAGE = 24

        private val MORE_SERVERS_DELAY = 1500.milliseconds

        /** Names of the original audio in the playlists of dub and sub servers. */
        private val ORIGINAL_AUDIO_NAMES = setOf("Original", "Native", "Japanese")

        // Some playlists give the bandwidth in kbps instead of bps
        private val BOGUS_BITRATE_REGEX = Regex(""" - (?:\d+ bps|\d{1,2} kbps)$""")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "both"

        private const val PREF_TITLE_KEY = "pref_title"
        private const val PREF_TITLE_DEFAULT = "english"

        private const val PREF_MACHINE_SUBS_KEY = "pref_machine_subs"
    }
}
