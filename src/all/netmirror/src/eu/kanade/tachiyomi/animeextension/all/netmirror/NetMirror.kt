package eu.kanade.tachiyomi.animeextension.all.netmirror

import androidx.preference.PreferenceScreen
import aniyomi.lib.cloudflareinterceptor.CloudflareInterceptor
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

@Source
abstract class NetMirror :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    private val platform: Platform
        get() = PLATFORMS.getValue(name)

    private val mobileHomeUrl: String
        get() = "$baseUrl/home?app=1"

    override val homePageUrl: String
        get() = mobileHomeUrl

    private fun apiUrl(file: String): HttpUrl {
        val path = if (platform.path.isEmpty()) file else "${platform.path}/$file"
        return "$baseUrl/$path".toHttpUrl().newBuilder()
            .addQueryParameter("t", (System.currentTimeMillis() / 1000).toString())
            .build()
    }

    private fun posterUrl(id: String) = "https://imgcdn.kim/${platform.posterPath}/$id.jpg"

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .addNetworkInterceptor { addPlatformCookies(it) }
        .addInterceptor(CloudflareInterceptor(network.client, USER_AGENT))

    // Not addCookie: it also stores the cookies in the WebView cookie store, which backs the app's cookie
    // jar, so one platform's ott and studio would reach the requests of the others
    private fun addPlatformCookies(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isSiteHost()) return chain.proceed(request)
        val cookies = request.header("Cookie")?.split("; ").orEmpty()
            .filter { it.isNotEmpty() && it.substringBefore('=') !in PLATFORM_COOKIES } + platformCookies()
        return chain.proceed(request.newBuilder().header("Cookie", cookies.joinToString("; ")).build())
    }

    private fun platformCookies(): List<String> = listOfNotNull(
        "ott=${platform.ott}",
        "hd=on",
        platform.studio?.let { "studio=$it" },
    )

    /**
     * The `t_hash_t` cookie the site sets once its check is passed in WebView, whose cookie store
     * backs the app's cookie jar.
     */
    private fun sessionCookie(): String? = client.cookieJar.loadForRequest(mobileHomeUrl.toHttpUrl())
        .firstOrNull { it.name == SESSION_COOKIE }?.value?.takeIf { it.isNotEmpty() }

    // The site serves its API to its own app, which it recognises by these headers
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
        .set("Accept-Language", "en-IN,en-US;q=0.9,en;q=0.8")
        .set("Referer", mobileHomeUrl)
        .set("sec-ch-ua", "\"Not(A:Brand\";v=\"8\", \"Chromium\";v=\"144\", \"Android WebView\";v=\"144\"")
        .set("sec-ch-ua-mobile", "?0")
        .set("sec-ch-ua-platform", "\"Android\"")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-User", "?1")
        .set("Upgrade-Insecure-Requests", "1")
        .set("User-Agent", USER_AGENT)
        .set("X-Requested-With", "XMLHttpRequest")

    private val playlistHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "*/*")
            .set("X-Requested-With", APP_REQUESTED_WITH)
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .removeAll("Sec-Fetch-User")
            .removeAll("Upgrade-Insecure-Requests")
            .build()

    // ============================== Popular ===============================

    // The home page lists posters without titles, which are fetched for one page at a time
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val ids = siteRequest(mobileHomeUrl.toHttpUrl()).useAsJsoup()
            .select("#top10 [data-post], .tray-container article [data-post]")
            .map { it.attr("data-post") }
            .filter { it.isNotEmpty() }
            .distinct()
        val pageIds = ids.drop((page - 1) * POPULAR_PAGE_SIZE).take(POPULAR_PAGE_SIZE)
        return AnimesPage(fetchAnimes(pageIds.map { it to "" }), ids.size > page * POPULAR_PAGE_SIZE)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = apiUrl("search.php").newBuilder()
            .addQueryParameter("s", query)
            .build()
        val animes = siteJson<SearchResponse>(url).searchResult.mapNotNull { item ->
            val title = item.t?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (item.id.isEmpty()) return@mapNotNull null
            SAnime.create().apply {
                this.url = item.id
                this.title = title
                thumbnail_url = posterUrl(item.id)
            }
        }
        return AnimesPage(animes, false)
    }

    // =========================== Anime Details ============================

    // The site's check shows on its home page, which has no page per title
    override fun getAnimeUrl(anime: SAnime): String = mobileHomeUrl

    override fun getEpisodeUrl(episode: SEpisode): String = mobileHomeUrl

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val post = fetchPost(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) post.toSAnime(anime, posterUrl(anime.url)) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(anime.url, post) else episodes,
        )
    }

    private fun postUrl(id: String): HttpUrl = apiUrl("post.php").newBuilder()
        .addQueryParameter("id", id)
        .build()

    private suspend fun fetchPost(id: String): PostResponse = siteJson(postUrl(id))

    // ============================ Related Anime ===========================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val suggestions = fetchPost(anime.url).suggest.orEmpty()
            .mapNotNull { suggest ->
                val id = suggest.id?.trim()?.takeIf { it.isNotEmpty() && it != anime.url } ?: return@mapNotNull null
                id to suggest.title?.trim().orEmpty()
            }
            .distinctBy { it.first }
            .take(12)
        if (suggestions.isEmpty()) return emptyList()

        val animes = fetchAnimes(suggestions)
        return if (animes.isEmpty()) emptyList() else listOf(Related("More Like This", animes))
    }

    /** Entries for [items], ids with their titles, fetching the titles that are empty. */
    private suspend fun fetchAnimes(items: List<Pair<String, String>>): List<SAnime> = coroutineScope {
        val permits = Semaphore(TITLE_REQUESTS)
        items.map { (id, knownTitle) ->
            async {
                val title = knownTitle.ifEmpty {
                    permits.withPermit { attempt("") { fetchPost(id).title?.trim().orEmpty() } }
                }
                if (title.isEmpty()) return@async null
                SAnime.create().apply {
                    url = id
                    this.title = title
                    thumbnail_url = posterUrl(id)
                }
            }
        }.awaitAll().filterNotNull()
    }

    // ============================== Episodes ==============================

    /** The post lists the episodes of its last season; earlier ones are fetched separately. */
    private suspend fun fetchEpisodes(id: String, post: PostResponse): List<SEpisode> {
        val firstPage = post.episodes.orEmpty().filterNotNull()
        if (firstPage.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    url = id
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        val earlierSeasons = coroutineScope {
            post.season.orEmpty().dropLast(1).map { season ->
                async { fetchSeasonEpisodes(id, season.id, 1) }
            }.awaitAll().flatten()
        }
        val lastSeason = firstPage.map { it.toSEpisode() } +
            post.nextPageSeason.takeIf { post.nextPageShow == 1 && !it.isNullOrEmpty() }
                ?.let { fetchSeasonEpisodes(id, it, 2) }
                .orEmpty()
        return (earlierSeasons + lastSeason).reversed()
    }

    private suspend fun fetchSeasonEpisodes(seriesId: String, seasonId: String, firstPage: Int): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val seenIds = mutableSetOf<String>()
        var page = firstPage
        while (true) {
            val url = apiUrl("episodes.php").newBuilder()
                .addQueryParameter("s", seasonId)
                .addQueryParameter("series", seriesId)
                .addQueryParameter("page", page.toString())
                .build()
            val response = siteJson<EpisodesResponse>(url)
            val pageEpisodes = response.episodes?.filterNotNull()
            // Stops on an empty page, or on one the site repeats
            if (pageEpisodes.isNullOrEmpty() || !seenIds.add(pageEpisodes.first().id)) break
            pageEpisodes.mapTo(episodes) { it.toSEpisode() }
            if (response.nextPageShow != 1) break
            page++
        }
        return episodes
    }

    // ============================ Video Links =============================

    // The player only shows the errors of this step, such as a missing session, so the videos load here
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterUrl = episode.url, hosterName = "NetMirror", videoList = fetchVideos(episode.url)),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = fetchVideos(hoster.hosterUrl)

    private suspend fun fetchVideos(episodeId: String): List<Video> {
        val playlist = fetchPlaylist(episodeId) ?: return emptyList()

        val sources = playlist.flatMap { it.sources.orEmpty() }
            .mapNotNull { source ->
                val url = source.file?.fixUrl()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                source.label.orEmpty() to url
            }
            .distinctBy { it.second }
        if (sources.isEmpty()) return emptyList()

        val tracks = playlist.flatMap { it.tracks.orEmpty() }
        val subtitles = tracks
            .filter { it.kind.equals("captions", true) }
            .mapNotNull { track ->
                val url = track.file?.fixUrl()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                Track(url, track.label?.takeIf { it.isNotEmpty() } ?: "Subtitle")
            }
            .distinctBy { it.url }
        val internalData = tracks.thumbnailsUrl()?.let { "$THUMBNAILS_PREFIX$it" }.orEmpty()

        val playlistUtils = PlaylistUtils(client, headers)
        val baseMediaHeaders = playlistUtils.generateMasterHeaders(headers, mobileHomeUrl).newBuilder()
            .set("Accept", "*/*")
            .set("Referer", mobileHomeUrl)
            .set("User-Agent", USER_AGENT)
            .set("X-Requested-With", APP_REQUESTED_WITH)
            .set("Cookie", "hd=on")
            .build()
        val siteMediaHeaders = baseMediaHeaders.newBuilder().set("Cookie", mediaCookie()).build()

        // The session cookies are for the site only, not for the hosts its playlists point to
        fun mediaHeaders(url: String) = if (url.toHttpUrlOrNull()?.isSiteHost() == true) siteMediaHeaders else baseMediaHeaders

        val seen = mutableSetOf<String>()
        return sources.flatMap { (label, sourceUrl) ->
            val quality = QUALITY_PARAM_REGEX.find(sourceUrl)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
            val fallbackName = quality ?: label.ifEmpty { "Video" }
            attempt(emptyList()) {
                withContext(Dispatchers.IO) {
                    playlistUtils.extractFromHls(
                        playlistUrl = sourceUrl,
                        referer = mobileHomeUrl,
                        masterHeadersGen = { _, _ -> mediaHeaders(sourceUrl) },
                        videoHeadersGen = { _, _, videoUrl -> mediaHeaders(videoUrl) },
                        videoNameGen = { if (it == "Video") fallbackName else it },
                        subtitleList = subtitles,
                    )
                }
            }.ifEmpty {
                listOf(Video(videoUrl = sourceUrl, videoTitle = fallbackName, headers = mediaHeaders(sourceUrl), subtitleTracks = subtitles))
            }
        }
            .filter { !it.videoUrl.isDecoy() && seen.add(IN_PARAM_REGEX.replace(it.videoUrl, "")) }
            .map { video ->
                Video(
                    videoUrl = video.videoUrl,
                    videoTitle = video.videoTitle,
                    resolution = video.videoTitle.resolution(),
                    headers = video.headers,
                    subtitleTracks = video.subtitleTracks,
                    audioTracks = video.audioTracks,
                    internalData = internalData,
                )
            }
    }

    private fun playlistUrl(episodeId: String): HttpUrl = apiUrl("playlist.php").newBuilder()
        .addQueryParameter("id", episodeId)
        .build()

    private suspend fun fetchPlaylist(episodeId: String): List<PlaylistItem>? {
        val response = siteRequest(playlistUrl(episodeId), playlistHeaders)
        return attempt(null) { response.parseAs<List<PlaylistItem>>(json) }?.takeIf { it.isNotEmpty() }
    }

    /** Players don't share [client]'s cookies, so streams carry them in their headers. */
    private fun mediaCookie(): String = (listOfNotNull(sessionCookie()?.let { "$SESSION_COOKIE=$it" }) + platformCookies())
        .joinToString("; ")

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val vttUrl = video.internalData.takeIf { it.startsWith(THUMBNAILS_PREFIX) }
            ?.removePrefix(THUMBNAILS_PREFIX)?.toHttpUrlOrNull() ?: return null
        val vttHeaders = headers.newBuilder().set("Cookie", "hd=on").build()
        return attempt(null) { VideoThumbnails.fromVtt(client.get(vttUrl, vttHeaders)) }
    }

    private fun List<PlaylistTrack>.thumbnailsUrl(): String? = firstOrNull { it.kind.equals("thumbnails", true) }
        ?.file?.fixUrl()?.takeIf { it.isNotEmpty() }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedBy { !it.videoTitle.contains(quality) }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    // ============================== Utilities =============================

    /** Makes a request to the site, which only answers with the session of a passed check. */
    private suspend fun siteRequest(url: HttpUrl, headers: Headers = this.headers): Response {
        if (sessionCookie() == null) throw SessionException()
        val response = client.get(url, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.isAdWall()) {
            response.close()
            throw SessionException()
        }
        return response
    }

    private suspend inline fun <reified T> siteJson(url: HttpUrl): T {
        val response = siteRequest(url)
        if (!response.isSuccessful) {
            response.close()
            throw IOException("HTTP error ${response.code}")
        }
        return response.parseAs(json)
    }

    private fun Response.isAdWall(): Boolean {
        // Only the path: a search query may contain the word too
        if (request.url.encodedPath.contains("verify")) return true
        if (!isSuccessful) return false
        val path = request.url.encodedPath
        return when {
            path.startsWith("/mobile/home") -> {
                val body = peekBody(32768).string()
                !body.contains("<title>Home - Android Mobile</title>", ignoreCase = true) &&
                    !body.contains("tray-container") &&
                    !body.contains("<article")
            }
            path.endsWith(".php") -> {
                val body = peekBody(32768).string()
                header("Content-Type").orEmpty().contains("html", ignoreCase = true) ||
                    body.trimStart().startsWith("<") ||
                    body.contains("Invalid User", ignoreCase = true) ||
                    body.contains(NO_SESSION_MARKER)
            }
            else -> false
        }
    }

    private fun String.fixUrl(): String {
        val url = replace("\\", "")
        return when {
            url.isEmpty() || url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            else -> baseUrl.toHttpUrl().resolve(url)?.toString().orEmpty()
        }
    }

    private fun HttpUrl.isSiteHost(): Boolean {
        val siteHost = baseUrl.toHttpUrl().host
        return host == siteHost || host.endsWith(".$siteHost")
    }

    private fun String.isDecoy() = contains(NO_SESSION_MARKER) || contains("/files/220884/")

    private fun String.resolution() = RESOLUTION_REGEX.find(this)?.groupValues?.get(1)?.toIntOrNull()

    private class Platform(val ott: String, val studio: String? = null) {
        val path = when (ott) {
            "nf" -> ""
            "pv" -> "pv"
            else -> "hs"
        }
        val posterPath = when (ott) {
            "nf" -> "poster/v"
            "pv" -> "pv/v"
            else -> "hs/v"
        }
    }

    companion object {
        // Keep in step with the sources in build.gradle.kts
        private val PLATFORMS = mapOf(
            "Netflix" to Platform("nf"),
            "Prime Video" to Platform("pv"),
            "Hotstar" to Platform("hs"),
            "Disney" to Platform("dp", "disney"),
            "Marvel" to Platform("dp", "marvel"),
            "Star Wars" to Platform("dp", "starwars"),
            "Pixar" to Platform("dp", "pixar"),
        )

        // Playlists without a valid session point at streams that don't exist
        private const val NO_SESSION_MARKER = "in=unknown::"
        private const val THUMBNAILS_PREFIX = "thumbs:"
        private const val POPULAR_PAGE_SIZE = 20
        private const val TITLE_REQUESTS = 5
        private const val SESSION_COOKIE = "t_hash_t"
        private val PLATFORM_COOKIES = setOf("ott", "hd", "studio")

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; RMX2117 Build/SP1A.210812.016; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/147.0.7727.55 Mobile Safari/537.36 /OS.Gatu v3.0"
        private const val APP_REQUESTED_WITH = "app.netmirror.netmirrornew"

        private val QUALITY_PARAM_REGEX = Regex("""[?&]q=([^&]+)""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val IN_PARAM_REGEX = Regex("""[?&]in=[^&]*""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")

        // Some fields are numbers or strings depending on the title
        private val json = Json(jsonInstance) { isLenient = true }
    }
}

private class SessionException : IOException("Open the source in WebView and complete NetMirror's check on its home page, then retry")

/** Runs [block], returning [default] on any failure but cancellation or a missing session. */
private inline fun <T> attempt(default: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: SessionException) {
    throw e
} catch (_: Exception) {
    default
}
