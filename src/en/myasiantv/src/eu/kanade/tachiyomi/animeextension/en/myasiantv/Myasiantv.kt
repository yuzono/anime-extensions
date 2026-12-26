package eu.kanade.tachiyomi.animeextension.en.myasiantv

import androidx.preference.PreferenceScreen
import aniyomi.lib.hlsdash.HlsDashServer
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Myasiantv :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds) { url ->
        url.host == baseUrl.toHttpUrlOrNull()?.host
    }

    override val streamInterceptors: List<StreamInterceptor> = listOf(KisskhSubtitleInterceptor())

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(POPULAR_PATH, page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(LATEST_PATH, page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getListing(filters.toListingPath(), page)

        val url = pageUrl(null, page).newBuilder()
            .addQueryParameter("type", "movies")
            .addQueryParameter("s", query.trim())
            .build()
        return client.get(url, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup().toAnimesPage() }
    }

    override fun getFilterList(): AnimeFilterList = eu.kanade.tachiyomi.animeextension.en.myasiantv.getFilterList()

    private suspend fun getListing(path: String, page: Int): AnimesPage {
        val animesPage = client.get(pageUrl(path, page), cacheControl = CacheControl.FORCE_NETWORK)
            .use { it.asJsoup().toAnimesPage() }
        if (animesPage.animes.all { it.url.startsWith(SERIES_PREFIX) }) return animesPage

        // Recently Added lists episodes: one entry per drama, linked to the drama its episode page names.
        val animes = animesPage.animes
            .distinctBy { it.title }
            .parallelCatchingMapNotNull { anime ->
                if (anime.url.startsWith(SERIES_PREFIX)) return@parallelCatchingMapNotNull anime
                anime.apply { url = getSeriesPath(anime.url) ?: return@parallelCatchingMapNotNull null }
            }
            .distinctBy { it.url }
        return AnimesPage(animes, animesPage.hasNextPage)
    }

    private suspend fun getSeriesPath(episodeUrl: String): String? {
        val document = client.get(baseUrl + episodeUrl).use { it.asJsoup() }
        return document.selectFirst("div.category a[href]")?.absUrl("href")
            ?.toHttpUrlOrNull()?.encodedPath
            ?.takeIf { it.startsWith(SERIES_PREFIX) }
    }

    private fun pageUrl(path: String?, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        path?.split('/')?.forEach(::addPathSegment)
        if (page > 1) addPathSegment("page").addPathSegment(page.toString())
        addPathSegment("")
    }.build()

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select("div.content-left ul.switch-block > li").mapNotNull { it.toSAnime() }
            .distinctBy { it.url }
        val hasNextPage = selectFirst("div.pagination a.next") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst("a[href]") ?: return null
        val href = link.absUrl("href").ifEmpty { return null }
        val animeTitle = selectFirst("h3.title")?.text()?.ifEmpty { null }
            ?: link.attr("title").trim().ifEmpty { return null }
        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            title = animeTitle
            thumbnail_url = selectFirst("img")?.imageUrl()
        }
    }

    private fun Element.imageUrl(): String? = absUrl("data-original").ifEmpty { absUrl("src") }
        .takeIf { it.isNotEmpty() && !it.startsWith("data:") }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get(baseUrl + anime.url, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodes() else episodes,
        )
    }

    private fun Document.toAnimeDetails(anime: SAnime): SAnime {
        val details = selectFirst("div.details")
        val fields = details?.select("div.info p").orEmpty()
        fun field(label: String) = fields.firstOrNull { it.selectFirst("span")?.text()?.startsWith(label) == true }
        fun links(label: String) = field(label)?.select("a")?.joinToString { it.text() }?.ifEmpty { null }

        // The synopsis follows the paragraph holding only the "Description:" label.
        val synopsis = field("Description")?.nextElementSiblings()
            ?.takeWhile { it.tagName() == "p" && it.selectFirst("span") == null }
            ?.joinToString("\n\n") { it.text() }
        val statusText = field("Status")?.text()?.lowercase().orEmpty()
        val director = links("Director")
        val network = links("Original Network")
        val country = links("Country")
        val released = links("Released")
        val otherNames = links("Other name")

        return SAnime.create().apply {
            url = anime.url
            title = details?.selectFirst("h1")?.text()?.ifEmpty { null } ?: anime.title
            thumbnail_url = details?.selectFirst("div.img img")?.imageUrl() ?: anime.thumbnail_url
            genre = links("Genre")
            author = director
            status = when {
                "ongoing" in statusText -> SAnime.ONGOING
                "completed" in statusText -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (otherNames != null) append("Other names: $otherNames\n")
                if (country != null) append("Country: $country\n")
                if (network != null) append("Network: $network\n")
                if (director != null) append("Director: $director\n")
                if (released != null) append("Released: $released\n")
                if (!synopsis.isNullOrEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append(synopsis)
                }
            }.trim()
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    private fun Document.toEpisodes(): List<SEpisode> {
        val items = select("ul.all-episode > li")
        return items.mapIndexedNotNull { index, item ->
            val link = item.selectFirst("a[href]") ?: return@mapIndexedNotNull null
            val href = link.absUrl("href").ifEmpty { return@mapIndexedNotNull null }
            val title = item.selectFirst("h3.title")?.text().orEmpty()
            val number = EPISODE_NUMBER_REGEX.find(title)?.groupValues?.get(1)

            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                name = number?.let { "Episode $it" } ?: title.ifEmpty { "Episode ${items.size - index}" }
                episode_number = number?.toFloatOrNull() ?: (items.size - index).toFloat()
                scanlator = item.selectFirst("span.type")?.text()?.ifEmpty { null }
                date_upload = parseRelativeDate(item.selectFirst("span.time")?.text())
            }
        }
    }

    private fun parseRelativeDate(text: String?): Long {
        val match = RELATIVE_DATE_REGEX.find(text?.lowercase() ?: return 0L) ?: return 0L
        val amount = match.groupValues[1].toInt()
        val field = when (match.groupValues[2]) {
            "second" -> Calendar.SECOND
            "minute" -> Calendar.MINUTE
            "hour" -> Calendar.HOUR_OF_DAY
            "day" -> Calendar.DAY_OF_YEAR
            "week" -> Calendar.WEEK_OF_YEAR
            "month" -> Calendar.MONTH
            else -> Calendar.YEAR
        }
        return Calendar.getInstance().apply { add(field, -amount) }.timeInMillis
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val servers = document.select("div.anime_muti_link li[data-video]")
            .map { it.absUrl("data-video") to it.ownText() }
            .ifEmpty {
                document.select("div.watch_video iframe")
                    .map { it.absUrl("data-src").ifEmpty { it.absUrl("src") } to "" }
            }
            .filter { it.first.isNotEmpty() }
            .distinctBy { it.first }

        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return servers
            .mapIndexed { index, (url, label) -> Hoster(hosterUrl = url, hosterName = label.ifEmpty { "Server ${index + 1}" }) }
            .sortedByDescending { it.hosterName.contains(server, ignoreCase = true) }
    }

    // PlaylistUtils and the universal extractor block on network calls, so run them off the caller's dispatcher.
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl.toHttpUrlOrNull() ?: return@withContext emptyList()
        val name = hoster.hosterName.removeSuffix(" Server")
        val videos = when {
            url.encodedPath.endsWith("/player_embed.php") -> getStandardVideos(url, name)
            url.encodedPath.endsWith("/kisskh-player.php") -> getBackupVideos(url, name)
            url.encodedPath.endsWith(".m3u8") -> playlistUtils.extractFromHls(url.toString(), referer = "$baseUrl/")
            else -> universalExtractor.videosFromUrl(url.toString(), headers)
        }
        videos.sortVideos()
    }

    private suspend fun getStandardVideos(embedUrl: HttpUrl, name: String): List<Video> {
        if (embedUrl.queryParameter("episode").isNullOrEmpty()) return emptyList()
        val referer = "https://${embedUrl.host}/"
        val playerHeaders = headers.newBuilder()
            .set("Referer", embedUrl.toString())
            .set("Accept", "application/json")
            .build()
        val sourceUrl = embedUrl.newBuilder().encodedPath("/player_source.php").build()
        val sources = client.get(sourceUrl, playerHeaders, CacheControl.FORCE_NETWORK).parseAs<PlayerSourceDto>()
            .takeIf { it.ok }
            ?.let { dto -> dto.list.ifEmpty { listOfNotNull(dto.src) } }
            ?.distinct()
            .orEmpty()
        if (sources.isEmpty()) return emptyList()

        val subtitles = nullOnError { getStandardSubtitles(embedUrl, referer) }.orEmpty()
        return sources.parallelCatchingFlatMap { source ->
            val host = source.toHttpUrlOrNull()?.host ?: return@parallelCatchingFlatMap emptyList()
            playlistUtils.extractFromHls(
                playlistUrl = source,
                referer = referer,
                videoNameGen = { quality -> if (quality == "Video") "$name - $host" else "$name - $host - $quality" },
                subtitleList = subtitles,
            )
        }
    }

    private suspend fun getStandardSubtitles(embedUrl: HttpUrl, referer: String): List<Track> {
        val html = client.get(embedUrl, cacheControl = CacheControl.FORCE_NETWORK).use { it.body.string() }
        val subtitleApi = SUBTITLE_API_REGEX.find(html)?.groupValues?.get(1)?.parseAs<String>()
            ?.ifEmpty { null } ?: return emptyList()
        val apiHeaders = headers.newBuilder().set("Referer", referer).build()
        return client.get(subtitleApi, apiHeaders, CacheControl.FORCE_NETWORK).parseAs<List<PlayerSubtitleDto>>()
            .mapNotNull { subtitle ->
                val url = subtitle.url?.ifEmpty { null } ?: return@mapNotNull null
                Track(url, subtitle.lang?.toLanguageName() ?: "Subtitle")
            }
    }

    private fun String.toLanguageName(): String = Locale.forLanguageTag(this).getDisplayLanguage(Locale.ENGLISH).ifEmpty { this }

    private suspend fun getBackupVideos(playerUrl: HttpUrl, name: String): List<Video> {
        val html = client.get(playerUrl, cacheControl = CacheControl.FORCE_NETWORK).use { it.body.string() }
        val source = KISSKH_SOURCE_REGEX.find(html)?.groupValues?.get(1)?.parseAs<String>()
            ?.takeIf { it.toHttpUrlOrNull() != null } ?: return emptyList()
        val subtitles = KISSKH_SUBTITLES_REGEX.find(html)?.groupValues?.get(1)
            ?.let { json -> nullOnError { json.parseAs<List<KisskhSubtitleDto>>() } }
            .orEmpty()
            .mapNotNull { subtitle ->
                val url = subtitle.url?.ifEmpty { null } ?: return@mapNotNull null
                Track(url, subtitle.label?.ifEmpty { null } ?: "Subtitle")
            }

        val referer = "$baseUrl/"
        return if (".m3u8" in source) {
            playlistUtils.extractFromHls(
                playlistUrl = source,
                referer = referer,
                videoNameGen = { quality -> if (quality == "Video") name else "$name - $quality" },
                subtitleList = subtitles,
            ).parallelMap { video -> if (video.videoUrl == source) video else video.seekable() }
        } else {
            listOf(
                Video(
                    videoUrl = source,
                    videoTitle = name,
                    headers = playlistUtils.generateMasterHeaders(headers, referer),
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    // The multi-quality playlists are fMP4 HLS (EXT-X-MAP, video-only variants with a separate audio playlist),
    // which the app's FFmpeg can't resume after a seek, so they are played as DASH over loopback.
    private suspend fun Video.seekable(): Video {
        val videoHeaders = headers ?: this@Myasiantv.headers
        val audioUrl = audioTracks.firstOrNull()?.url
        return nullOnError {
            val isFmp4 = listOfNotNull(videoUrl, audioUrl).all { url ->
                client.get(url, videoHeaders, CacheControl.FORCE_NETWORK).use { "#EXT-X-MAP:" in it.body.string() }
            }
            if (isFmp4) {
                copy(videoUrl = HlsDashServer.register(client, videoHeaders, videoUrl, audioUrl), audioTracks = emptyList())
            } else {
                null
            }
        } ?: this
    }

    // Subtitles and the DASH wrapping are optional: a failure drops them, not the videos. Cancellation still propagates.
    private inline fun <T> nullOnError(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!.removeSuffix(" Server")
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.startsWith(server, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality) },
        )
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = listOf("Standard Server", "Backup Server"),
            entryValues = listOf("Standard Server", "Backup Server"),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
    }

    companion object {
        private const val SERIES_PREFIX = "/series/"

        private val EPISODE_NUMBER_REGEX = Regex("""Episode\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val RELATIVE_DATE_REGEX = Regex("""(\d+)\s+(second|minute|hour|day|week|month|year)""")
        private val SUBTITLE_API_REGEX = Regex("""var\s+subApi\s*=\s*("(?:[^"\\]|\\.)*")""")
        private val KISSKH_SOURCE_REGEX = Regex("""var\s+src\s*=\s*("(?:[^"\\]|\\.)*")""")
        private val KISSKH_SUBTITLES_REGEX = Regex("""var\s+subtitleList\s*=\s*(\[.*?\])\s*;""")

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Standard Server"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
