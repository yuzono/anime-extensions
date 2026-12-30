package eu.kanade.tachiyomi.animeextension.en.dramanice

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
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
import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.decodeHex
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Dramanice :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing("most-popular-drama", page)

    // ============================== Latest ================================

    // The home page's Recently Added block is a single page of the newest episodes (it is the
    // same on /page/N/). Each links to an episode page, which links to its drama: resolve that,
    // so an entry has the same url as in Popular and search, one entry per drama.
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val animes = client.get(pageUrl(null, 1), cacheControl = CacheControl.FORCE_NETWORK)
            .use { it.asJsoup().toAnimes(LATEST_SELECTOR) }
            .distinctBy { it.title to it.thumbnail_url }
            .parallelCatchingMapNotNull { anime ->
                val dramaPath = getDramaPath(anime.url) ?: return@parallelCatchingMapNotNull null
                anime.apply { url = dramaPath }
            }
            .distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    private suspend fun getDramaPath(episodeUrl: String): String? {
        val document = client.get(baseUrl + episodeUrl).use { it.asJsoup() }
        val href = document.selectFirst(".pdtb10 a[href*=/drama/]")?.absUrl("href")
        return href?.toHttpUrlOrNull()?.encodedPath?.takeIf { it.startsWith("/drama/") }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = pageUrl(null, page).newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
            return client.get(url, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup().toAnimesPage(LISTING_SELECTOR) }
        }
        val path = filters.toListingPath() ?: return getLatestUpdates(page)
        return getListing(path, page)
    }

    override fun getFilterList(): AnimeFilterList = eu.kanade.tachiyomi.animeextension.en.dramanice.getFilterList()

    private suspend fun getListing(path: String?, page: Int): AnimesPage = client.get(pageUrl(path, page), cacheControl = CacheControl.FORCE_NETWORK)
        .use { it.asJsoup().toAnimesPage(LISTING_SELECTOR) }

    private fun pageUrl(path: String?, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        path?.split('/')?.forEach(::addPathSegment)
        if (page > 1) addPathSegment("page").addPathSegment(page.toString())
        addPathSegment("")
    }.build()

    private fun Document.toAnimes(selector: String): List<SAnime> = select(selector).mapNotNull { it.toSAnime() }

    private fun Document.toAnimesPage(selector: String): AnimesPage {
        // A missing listing redirects to the home page, whose entries are episodes, not dramas.
        val animes = toAnimes(selector).filter { it.url.startsWith("/drama/") }.distinctBy { it.url }
        val hasNextPage = selectFirst("div.pagination li.selected ~ li") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst(".img a[href], .name a[href]") ?: return null
        val href = link.absUrl("href").ifEmpty { return null }
        val animeTitle = link.attr("title").ifBlank { selectFirst(".name a")?.text() }
            ?.trim()?.ifEmpty { null } ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            title = animeTitle
            thumbnail_url = selectFirst(".img img")?.imageUrl()
        }
    }

    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }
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
        val info = selectFirst("div.info_right")
        fun field(label: String) = info?.select("p")?.firstOrNull { it.ownText().startsWith(label) }

        val synopsis = selectFirst("div.info_des")?.text()
        val statusText = field("Status:")?.text()?.lowercase().orEmpty()
        val director = field("Director:")?.text()?.substringAfter("Director:")?.trim()
        val country = field("Country:")?.select("a")?.joinToString { it.text() }
        val released = field("Released:")?.select("a")?.joinToString { it.text() }
        val otherNames = info?.select(".other_name a")?.joinToString { it.text() }

        return SAnime.create().apply {
            url = anime.url
            title = info?.selectFirst("h2")?.text()?.ifEmpty { null } ?: anime.title
            thumbnail_url = selectFirst(".img_cover img")?.imageUrl() ?: anime.thumbnail_url
            genre = field("Genre:")?.select("a")?.joinToString { it.text() }?.ifEmpty { null }
            author = director?.ifEmpty { null }
            status = when {
                "ongoing" in statusText || "airing" in statusText -> SAnime.ONGOING
                "completed" in statusText -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (!director.isNullOrEmpty()) append("Director: $director\n")
                if (!country.isNullOrEmpty()) append("Country: $country\n")
                if (!released.isNullOrEmpty()) append("Released: $released\n")
                if (!otherNames.isNullOrEmpty()) append("Other names: $otherNames\n")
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
        val items = select("ul.list_episode li a[href]")
        return items.mapIndexedNotNull { index, link ->
            val href = link.absUrl("href").ifEmpty { return@mapIndexedNotNull null }
            val episodeName = link.select("span").lastOrNull()?.text()?.ifEmpty { null }
                ?: link.text().ifEmpty { "Episode ${items.size - index}" }
            val number = EPISODE_NUMBER_REGEX.find(episodeName)?.groupValues?.get(1)?.toFloatOrNull()
            val isSub = link.hasClass("SUB") || link.selectFirst(".SUB") != null
            val isDub = link.hasClass("DUB") || link.selectFirst(".DUB") != null

            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                name = episodeName
                episode_number = number ?: (items.size - index).toFloat()
                scanlator = when {
                    isSub && isDub -> "Sub / Dub"
                    isDub -> "Dub"
                    isSub -> "Sub"
                    else -> null
                }
            }
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val servers = document.select(".anime_muti_link li[data-video]")
            .map { it.attr("abs:data-video") to it.ownText() }
            .ifEmpty {
                document.select(".play-video iframe")
                    .map { it.absUrl("data-src").ifEmpty { it.absUrl("src") } to "" }
            }
            .filter { it.first.isNotEmpty() }
            .distinctBy { it.first }

        val hosters = servers.flatMapIndexed { index, (url, label) ->
            val name = label.ifEmpty { "Server ${index + 1}" }
            when {
                DRAMAVIDEO_HOST in url -> getDramavideoHosters(url)
                    .ifEmpty { listOf(Hoster(hosterUrl = url, hosterName = "Dramanice - $name", internalData = EXPAND_LATER)) }

                "kisskh" in url || "zumivids" in url -> getKisskhHosters(url)
                    .ifEmpty { listOf(Hoster(hosterUrl = url, hosterName = "KissKH", internalData = EXPAND_LATER)) }

                else -> listOf(Hoster(hosterUrl = url, hosterName = name))
            }
        }

        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return hosters
            .withoutExcluded()
            .distinctBy { it.hosterUrl }
            .sortedByDescending { it.hosterName.contains(server, ignoreCase = true) }
    }

    private fun List<Hoster>.withoutExcluded(): List<Hoster> {
        val excluded = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()).orEmpty()
        return filter { hoster -> excluded.none { it.equals(hoster.hosterName, ignoreCase = true) } }
    }

    private suspend fun getDramavideoHosters(watchUrl: String): List<Hoster> {
        val document = nullOnError { client.get(watchUrl, cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup() } }
            ?: return emptyList()
        return document.select(".list-server-items li.linkserver").mapNotNull { item ->
            val provider = item.attr("data-provider").ifEmpty { return@mapNotNull null }
            val code = item.attr("data-video").ifEmpty { return@mapNotNull null }
            val playerUrl = HttpUrl.Builder()
                .scheme("https")
                .host(DRAMAVIDEO_PLAYER_HOST)
                .addPathSegment("")
                .addQueryParameter("id", code)
                .addQueryParameter("sv", provider)
                .build()
            Hoster(
                hosterUrl = playerUrl.toString(),
                hosterName = "Dramanice - ${item.ownText().ifEmpty { "Server $provider" }}",
            )
        }
    }

    private suspend fun getKisskhHosters(url: String): List<Hoster> {
        val document = nullOnError { client.get(url).use { it.asJsoup() } } ?: return emptyList()
        val hosters = document.select(".server-item[data-video], li.linkserver[data-video]").mapNotNull { item ->
            val video = item.attr("abs:data-video").ifEmpty { return@mapNotNull null }
            val server = item.attr("data-server").ifBlank { item.ownText() }.ifBlank { "Vidmoly" }
                .replaceFirstChar { it.uppercase() }
            Hoster(hosterUrl = video, hosterName = "KissKH - $server")
        }
        if (hosters.isNotEmpty()) return hosters

        val embed = document.selectFirst("iframe#embedvideo[src]")?.absUrl("src")?.ifEmpty { null }
            ?: return emptyList()
        return listOf(Hoster(hosterUrl = embed, hosterName = "KissKH - Video"))
    }

    // A server page that fails to load falls back to one hoster for it; cancellation still propagates.
    private inline fun <T> nullOnError(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // Most extractors block on network calls, and the universal one waits for a WebView on the
    // main thread, so run them off the caller's dispatcher.
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        // A server page that failed while listing hosters is expanded here, with the same exclusions.
        if (hoster.internalData == EXPAND_LATER) {
            val children = if (DRAMAVIDEO_HOST in url) getDramavideoHosters(url) else getKisskhHosters(url)
            if (children.isNotEmpty()) {
                return@withContext children.withoutExcluded().parallelCatchingFlatMap { fetchVideoList(it) }.sortVideos()
            }
        }
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        val videos = when {
            host == DRAMAVIDEO_PLAYER_HOST -> getDramavideoVideos(url)
            DRAMAVIDEO_HOST in host -> emptyList()
            "vidmoly" in host -> vidMolyExtractor.videosFromUrl(url)
            "streamtape" in host -> streamtapeExtractor.videosFromUrl(url)
            "mixdrop" in host -> mixDropExtractor.videosFromUrl(url)
            "dood" in host || "ds2play" in host -> doodExtractor.videosFromUrl(url)
            "filemoon" in host || "moonplayer" in host -> filemoonExtractor.videosFromUrl(url, headers = headers)
            ".m3u8" in url -> playlistUtils.extractFromHls(url, referer = "$baseUrl/")
            else -> universalExtractor.videosFromUrl(url, headers)
        }
        videos.sortVideos()
    }

    private suspend fun getDramavideoVideos(playerUrl: String): List<Video> {
        val playerHeaders = headers.newBuilder()
            .set("Referer", "https://$DRAMAVIDEO_HOST/")
            .build()
        val html = client.get(playerUrl, playerHeaders, CacheControl.FORCE_NETWORK).use { it.body.string() }

        val encData = ENC_DATA_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val keyHex = KEY_HEX_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val ivHex = IV_HEX_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val player = CryptoAES.decrypt(encData, keyHex.decodeHex(), ivHex.decodeHex())
            .ifEmpty { return emptyList() }

        val sources = SOURCES_REGEX.find(player)?.groupValues?.get(1)
            ?.parseAs<List<PlayerSource>>().orEmpty()
        val subtitles = TRACKS_REGEX.find(player)?.groupValues?.get(1)
            ?.parseAs<List<PlayerTrack>>().orEmpty()
            .filter { it.kind == null || it.kind == "captions" || it.kind == "subtitles" }
            .map { Track(it.file, it.label ?: "Subtitle") }

        val referer = "https://$DRAMAVIDEO_PLAYER_HOST/"
        return sources.flatMap { source ->
            if (source.type == null || source.type == "hls") {
                playlistUtils.extractFromHls(
                    playlistUrl = source.file,
                    referer = referer,
                    videoNameGen = { quality -> if (quality == "Video") source.label ?: quality else quality },
                    subtitleList = subtitles,
                )
            } else {
                listOf(
                    Video(
                        videoUrl = source.file,
                        videoTitle = source.label ?: "Video",
                        headers = playlistUtils.generateMasterHeaders(headers, referer),
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = listOf("Dramanice HD", "Dramanice Fast", "Dramanice Standard", "Vidmoly", "Streamtape", "MixDrop"),
            entryValues = listOf("HD", "Fast", "Standard", "Vidmoly", "Streamtape", "MixDrop"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            default = emptySet(),
            title = "Exclude video servers",
            summary = "Servers to hide from the server list",
            entries = EXCLUDABLE_SERVERS,
            entryValues = EXCLUDABLE_SERVERS,
        )
    }

    companion object {
        private const val LISTING_SELECTOR = ".content_left ul.items > li"
        private const val LATEST_SELECTOR = "#load_intro_top ul.items > li"

        private const val DRAMAVIDEO_HOST = "dramavideo.se"
        private const val DRAMAVIDEO_PLAYER_HOST = "player.dramavideo.se"
        private const val EXPAND_LATER = "expand_later"

        private val EPISODE_NUMBER_REGEX = Regex("""(?:Ep|Episode)\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
        private val ENC_DATA_REGEX = Regex("""encData\s*=\s*["']([^"']+)["']""")
        private val KEY_HEX_REGEX = Regex("""keyHex\s*=\s*["']([^"']+)["']""")
        private val IV_HEX_REGEX = Regex("""ivHex\s*=\s*["']([^"']+)["']""")
        private val SOURCES_REGEX = Regex("""sources\s*=\s*JSON\.parse\(`([^`]*)`\)""")
        private val TRACKS_REGEX = Regex("""tracks\s*=\s*JSON\.parse\(`([^`]*)`\)""")

        private val EXCLUDABLE_SERVERS = listOf(
            "Dramanice - HD Server",
            "Dramanice - Fast Server",
            "Dramanice - Standard Server",
            "KissKH - Vidmoly",
            "KissKH - Streamtape",
            "KissKH - MixDrop",
        )

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "HD"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
    }
}
