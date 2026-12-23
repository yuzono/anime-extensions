package eu.kanade.tachiyomi.animeextension.en.watchanimez

import androidx.preference.PreferenceScreen
import aniyomi.lib.flixcloudextractor.FlixCloudExtractor
import aniyomi.lib.flixcloudextractor.FlixCloudStreamInterceptor
import aniyomi.lib.megaplayextractor.MegaPlayExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.head
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class WatchAnimeZ :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val apiUrl get() = "$baseUrl/api/v1"

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().set("Referer", "$baseUrl/")

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder {
        val host = baseUrl.toHttpUrl().host
        return rateLimit(permits = 5) { it.host == host }
    }

    private val flixCloudStream = FlixCloudStreamInterceptor { headers }

    override val streamInterceptors: List<StreamInterceptor> = listOf(flixCloudStream)

    // =============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getAnimePage("popular", page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getAnimePage("recent", page)

    private suspend fun getAnimePage(path: String, page: Int, params: Map<String, String> = emptyMap()): AnimesPage {
        val url = "$apiUrl/$path".toHttpUrl().newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
            addQueryParameter("page", page.toString())
            addQueryParameter("per_page", PAGE_SIZE.toString())
        }.build()
        val data = client.get(url).parseAs<ApiResponse<AnimePage>>().results
        return AnimesPage(data.results.map { it.toSAnime() }, data.hasNextPage)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.trim().toHttpUrlOrNull()?.takeIf { it.host == baseUrl.toHttpUrl().host }?.let { url ->
            val id = url.pathSegments.getOrNull(1)?.takeIf { url.pathSegments[0] in DEEPLINK_PATHS && it.toIntOrNull() != null }
                ?: throw Exception("Unsupported url")
            return AnimesPage(listOf(getInfo(id).toDetails()), false)
        }

        val params = buildMap {
            filters.filterIsInstance<SelectFilter>().forEach { if (it.value.isNotEmpty()) put(it.param, it.value) }
            filters.firstInstanceOrNull<YearFilter>()?.state?.trim()?.takeIf { it.isNotEmpty() }?.let { year ->
                if (year.toIntOrNull()?.let { it >= 1900 } != true) throw Exception("Enter a year such as 2024")
                put("year", year)
            }
            if (query.isNotBlank()) put("query", query.trim())
        }

        return when {
            query.isNotBlank() -> getAnimePage("search", page, params)
            params.isEmpty() -> getPopularAnime(page)
            else -> getAnimePage("filter", page, mapOf("sort" to "popularity") + params)
        }
    }

    override fun getFilterList() = getFilters()

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val info = getInfo(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) info.toDetails() else anime,
            episodes = if (fetchEpisodes) getEpisodes(info) else episodes,
        )
    }

    private suspend fun getInfo(id: String): Anime = client.get("$apiUrl/info/$id").parseAs<ApiResponse<Anime>>().results

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/${anime.url}"

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = coroutineScope {
        val relations = async { getRelations(anime.url).map { it.node } }
        val recommendations = client.get("$apiUrl/anime/${anime.url}/recommendations")
            .parseAs<ApiResponse<Recommendations>>().results.results
            .mapNotNull { it.mediaRecommendation }

        listOf("Related" to relations.await(), "Recommendations" to recommendations)
            .map { (name, entries) -> Related(name, entries.distinctBy { it.id }.map { it.toSAnime() }) }
            .filter { it.animes.isNotEmpty() }
    }

    private suspend fun getRelations(id: String): List<Relation> = client.get("$apiUrl/anime/$id/relations")
        .parseAs<ApiResponse<Relations>>().results.relations

    // ============================== Episodes ==============================

    private suspend fun getEpisodes(info: Anime): List<SEpisode> {
        val known = tolerate { getEpisodeList(info.id) }.getOrNull()?.episodes.orEmpty().associateBy { it.number }
        val dates = synchronized(dateFormat) { known.mapValues { dateFormat.tryParse(it.value.airDate) } }
        val now = System.currentTimeMillis()
        val lastDated = dates.filterValues { it in 1..now }.keys.maxOrNull() ?: 0
        // The upcoming status can be out of date.
        if (info.isUpcoming && lastDated == 0) return emptyList()
        val nextDated = dates.filter { (number, date) -> number > lastDated && date > now }.keys.minOrNull()
        val total = info.airedEpisodes(lastDated, nextDated, listed = known.size)

        val loadTitles = preferences.getBoolean(PREF_TITLES_KEY, true)
        val loadThumbnails = preferences.getBoolean(PREF_THUMBNAILS_KEY, true)
        val loadSummaries = preferences.getBoolean(PREF_SUMMARIES_KEY, true)

        return (total downTo 1).map { number ->
            val episode = known[number]
            SEpisode.create().apply {
                url = "${info.id}/$number"
                name = when {
                    info.format == "MOVIE" && total == 1 -> "Movie"
                    loadTitles && episode?.name != null -> "Episode $number - ${episode.name}"
                    else -> "Episode $number"
                }
                episode_number = number.toFloat()
                date_upload = dates[number] ?: 0L
                if (loadThumbnails) preview_url = episode?.thumbnail
                if (loadSummaries) summary = episode?.description?.trim()
            }
        }
    }

    private suspend fun getEpisodeList(id: Int): EpisodeList = client.get("$apiUrl/anime/$id/episodes")
        .parseAs<ApiResponse<EpisodeList>>().results

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (id, number) = episode.url.split('/')
        return "$baseUrl/watch/$id?ep=$number"
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (id, number) = episode.url.split('/').map { it.toInt() }
        val ids = tolerate { getEpisodeList(id) }.getOrNull()

        val servers = listOf<suspend () -> List<Hoster>>(
            { listOfNotNull(findMegaPlay(SERVER_SUB, "sub", id, ids?.malId, number)) },
            { listOfNotNull(findMegaPlay(SERVER_DUB, "dub", id, ids?.malId, number)) },
            { findFlixCloud(id, number) },
            { findVoe(id, number) },
            { listOfNotNull(findBlakite(id, ids, number)) },
        )
        val results = servers.parallelMap { tolerate { it() } }

        val hosters = results.flatMap { it.getOrDefault(emptyList()) }
        if (hosters.isEmpty()) results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        return hosters
    }

    // Some titles are only listed under their MyAnimeList id.
    private suspend fun findMegaPlay(name: String, type: String, id: Int, malId: Int?, number: Int): Hoster? = listOfNotNull("ani/$id", malId?.let { "mal/$it" })
        .map { "$MEGAPLAY_URL/stream/$it/$number/$type" }
        .firstOrNull { url -> MEGAPLAY_ID_REGEX.containsMatchIn(client.get(url).use { it.body.string() }) }
        ?.let { Hoster(hosterUrl = it, hosterName = name) }

    /** The site's MAMA server, or Selfhost 2, which plays MAMA's HD-2 file, when MAMA has nothing. */
    private suspend fun findFlixCloud(id: Int, number: Int): List<Hoster> {
        val servers = tolerate { client.get("$MAMA_URL/$id/$number").parseAs<FlixCloudServers>() }
        val hosters = servers.getOrNull()?.run { sub.mapNotNull { it.toHoster("Sub") } + dub.mapNotNull { it.toHoster("Dub") } }.orEmpty()
        if (hosters.isNotEmpty()) return hosters.distinctBy { it.hosterName }

        val page = client.get("$SELFHOST_URL/$id/$number").use { it.body.string() }
        val embedUrl = FLIXCLOUD_REGEX.find(page)?.value
        if (embedUrl == null) servers.getOrThrow()
        return listOfNotNull(embedUrl?.let { Hoster(hosterUrl = "$it?v=2", hosterName = SERVER_FLIXCLOUD_MULTI) })
    }

    private fun FlixCloudServer.toHoster(audio: String): Hoster? {
        if (!FLIXCLOUD_REGEX.matchesAt(dataLink, 0)) return null
        val url = dataLink.toHttpUrl().newBuilder()
        // A file has both languages, and starts with the original one.
        if (audio == "Dub") url.setQueryParameter("a", "1")
        return Hoster(
            hosterUrl = url.build().toString(),
            hosterName = if (hardsub) SERVER_FLIXCLOUD_HARDSUB else "$SERVER_FLIXCLOUD $serverName ($audio)",
        )
    }

    private suspend fun findVoe(id: Int, number: Int): List<Hoster> {
        val response = client.get("$MIRRORS_URL/api/anime/$id", ensureSuccess = false)
        if (!response.isSuccessful) {
            response.close()
            if (response.code == 404) return emptyList()
            throw Exception("HTTP error ${response.code}")
        }
        return response.parseAs<MirrorList>().episodes
            .filter { it.episode == number && !it.voeUrl.isNullOrBlank() }
            .distinctBy { it.voeUrl }
            // Most of the older files are gone.
            .parallelMapNotNull { mirror -> mirror.takeIf { isAvailable(it.voeUrl!!) } }
            .map { mirror ->
                val label = when (mirror.variant) {
                    "multi" -> "$SERVER_VOE (Multi Audio)"
                    "dual" -> "$SERVER_VOE (Dual Audio)"
                    else -> SERVER_VOE
                }
                Hoster(hosterUrl = mirror.voeUrl!!, hosterName = label)
            }
    }

    private suspend fun findBlakite(id: Int, ids: EpisodeList?, number: Int): Hoster? {
        val tmdbId = ids?.tmdbId ?: return null
        // Without a season the id is read as a movie's, and TMDB numbers movies and series separately.
        if (ids.seasonNumber == null && ids.total != 1) return null
        val url = BLAKITE_URL.toHttpUrl().newBuilder().addQueryParameter("tmdbId", tmdbId.toString()).apply {
            ids.seasonNumber?.let { season ->
                addQueryParameter("id", "$season-${number + previousCours(id, tmdbId, season)}")
            }
        }.build()
        val response = client.get(url).parseAs<BlakiteResponse>()
        return Hoster(hosterUrl = url.toString(), hosterName = SERVER_HINDI).takeIf { response.success && response.data?.dataId != null }
    }

    /**
     * Counts the episodes of the season that aired as earlier entries: Blakite numbers a whole TMDB season,
     * while its second cour is an entry of its own here that starts again at episode 1.
     */
    private suspend fun previousCours(id: Int, tmdbId: Int, season: Int): Int {
        val seen = mutableSetOf(id)
        var current = id
        var count = 0
        while (true) {
            val previous = getRelations(current.toString())
                .filter { it.relationType.equals("prequel", ignoreCase = true) && seen.add(it.node.id) }
                .firstNotNullOfOrNull { relation ->
                    getEpisodeList(relation.node.id)
                        .takeIf { it.tmdbId == tmdbId && it.seasonNumber == season }
                        ?.let { relation.node.id to (it.total ?: it.episodes.size) }
                } ?: return count
            current = previous.first
            count += previous.second
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferredServer
        return sortedByDescending { it.isServer(server) }
    }

    // Selfhost 2 has the HD-2 file with all its audio languages, so it stands in for both HD-2 servers.
    private fun Hoster.isServer(server: String) = hosterName.startsWith(server) ||
        (hosterName == SERVER_FLIXCLOUD_MULTI && server.startsWith(SERVER_FLIXCLOUD_HD2))

    private val preferredServer get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

    // =============================== Videos ===============================

    private val megaPlayExtractor by lazy { MegaPlayExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val flixCloudExtractor by lazy { FlixCloudExtractor(client, headers, flixCloudStream, preferences) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val videos = getVideos(hoster)
        if (!hoster.isServer(preferredServer)) return videos
        // Without a preferred video the app waits for every server before it plays
        return videos.sortVideos().mapIndexed { index, video -> if (index == 0) video.copy(preferred = true) else video }
    }

    private suspend fun getVideos(hoster: Hoster): List<Video> = when {
        hoster.hosterName == SERVER_SUB || hoster.hosterName == SERVER_DUB ->
            megaPlayExtractor.videosFromUrl(hoster.hosterUrl, headers, "$baseUrl/").map { it.forceMpegts() }
        hoster.hosterName == SERVER_HINDI -> getBlakiteVideos(hoster.hosterUrl)
        hoster.hosterName.startsWith(SERVER_FLIXCLOUD) ->
            flixCloudExtractor.videosFromUrl(hoster.hosterUrl, followEmbedTracks = hoster.hosterName != SERVER_FLIXCLOUD_MULTI)
        else -> withContext(Dispatchers.IO) { getVoeVideos(hoster.hosterUrl) }
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? = flixCloudExtractor.videoThumbnails(video)

    // MegaPlay serves its MPEG-TS segments with image and text extensions.
    private fun Video.forceMpegts() = copy(
        mpvArgs = mpvArgs.filterNot { it.first == "demuxer-lavf-o" } + ("demuxer-lavf-o" to "force_mpegts=1"),
        ffmpegStreamArgs = ffmpegStreamArgs.filterNot { it.first == "force_mpegts" } + ("force_mpegts" to "1"),
    )

    /**
     * The player can't seek in VOE's fragmented MP4 HLS streams, so one is only kept for a quality that has
     * no MP4 copy. The MP4s carry all the audio languages.
     */
    private fun getVoeVideos(url: String): List<Video> {
        val (streams, files) = voeExtractor.videosFromUrl(url).partition { ".m3u8" in it.videoUrl }
        val fileQualities = files.mapNotNull { it.resolution }.toSet()
        return files + streams.filterNot { stream -> fileQualities.any { "${it}p" in stream.videoTitle } }
    }

    private suspend fun getBlakiteVideos(url: String): List<Video> {
        val data = client.get(url).parseAs<BlakiteResponse>().data ?: return emptyList()
        val streams = if (data.format.equals("M3U8", ignoreCase = true)) {
            RANGE_REGEX.findAll(data.ranges.orEmpty()).mapNotNull { match ->
                val (range, height) = match.destructured
                QUALITY_CODES[height.toInt()]?.let { code ->
                    height.toInt() to "$code.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl&r_range=$range"
                }
            }.toList()
        } else {
            QUALITY_CODES.entries.take(data.qid ?: QUALITY_CODES.size).map { (height, code) -> height to "$code.mp4" }
        }
        return streams.map { (height, file) ->
            Video(
                videoUrl = "$RUMBLE_URL/${data.dataId}.$file",
                videoTitle = "${height}p",
                resolution = height,
                headers = headers,
            )
        }
            // Every quality is listed, also those whose file is missing.
            .parallelMapNotNull { video -> video.takeIf { isAvailable(it.videoUrl) } }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================= Preferences ============================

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
        screen.addSwitchPreference(
            key = PREF_TITLES_KEY,
            default = true,
            title = "Show episode titles",
            summary = "",
        )
        screen.addSwitchPreference(
            key = PREF_THUMBNAILS_KEY,
            default = true,
            title = "Show episode thumbnails",
            summary = "",
        )
        screen.addSwitchPreference(
            key = PREF_SUMMARIES_KEY,
            default = true,
            title = "Show episode summaries",
            summary = "They can contain spoilers",
        )
    }

    // =============================== Utils ================================

    /** Whether a file is still there. One that can't be checked, e.g. as its host is busy, counts as available. */
    private suspend fun isAvailable(url: String): Boolean = tolerate {
        client.head(url, ensureSuccess = false).use { it.code !in MISSING_CODES }
    }.getOrDefault(true)

    /** Like [runCatching], but lets a cancellation through. */
    private inline fun <T> tolerate(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    companion object {
        private const val PAGE_SIZE = 30
        private val DEEPLINK_PATHS = setOf("anime", "watch")

        private const val MEGAPLAY_URL = "https://megaplay.buzz"
        private const val MAMA_URL = "https://proxy.skillmds.tech/s6/servers"
        private const val SELFHOST_URL = "https://embed.animetvplus.site/home/embed/anilist"
        private const val MIRRORS_URL = "https://watchanimexembed.anshwatch.workers.dev"
        private const val BLAKITE_URL = "https://blakiteapi.xyz/api/get.php"
        private const val RUMBLE_URL = "https://hugh.cdn.rumble.cloud/video"

        private const val SERVER_SUB = "MegaPlay (Sub)"
        private const val SERVER_DUB = "MegaPlay (Dub)"
        private const val SERVER_FLIXCLOUD = "FlixCloud"
        private const val SERVER_FLIXCLOUD_HARDSUB = "$SERVER_FLIXCLOUD (Hard Sub)"
        private const val SERVER_FLIXCLOUD_HD2 = "$SERVER_FLIXCLOUD HD-2"
        private const val SERVER_FLIXCLOUD_MULTI = "$SERVER_FLIXCLOUD_HD2 (Multi Audio)"
        private const val SERVER_VOE = "VOE"
        private const val SERVER_HINDI = "Blakite (Hindi Dub)"
        private val SERVERS = listOf(
            SERVER_SUB,
            SERVER_DUB,
            "$SERVER_FLIXCLOUD HD-1 (Sub)",
            "$SERVER_FLIXCLOUD_HD2 (Sub)",
            SERVER_FLIXCLOUD_HARDSUB,
            "$SERVER_FLIXCLOUD HD-1 (Dub)",
            "$SERVER_FLIXCLOUD_HD2 (Dub)",
            SERVER_VOE,
            SERVER_HINDI,
        )

        private val QUALITY_CODES = linkedMapOf(240 to "oaa", 360 to "baa", 480 to "caa", 720 to "gaa", 1080 to "haa")
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p", "240p")

        // Rumble answers 403 for a missing file, VOE 404.
        private val MISSING_CODES = setOf(403, 404, 410)

        private val MEGAPLAY_ID_REGEX = Regex("""data-id="\d+"""")
        private val FLIXCLOUD_REGEX = Regex("""https://flixcloud\.cc/e/\w+""")
        private val RANGE_REGEX = Regex("""(\d+-\d+)\s*\(\s*(\d+)\s*p\s*\)""", RegexOption.IGNORE_CASE)

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = SERVER_SUB
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private const val PREF_TITLES_KEY = "pref_load_titles"
        private const val PREF_THUMBNAILS_KEY = "pref_load_thumbnails"
        private const val PREF_SUMMARIES_KEY = "pref_load_descriptions"
    }
}
