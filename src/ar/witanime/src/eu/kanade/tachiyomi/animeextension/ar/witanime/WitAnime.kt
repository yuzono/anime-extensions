package eu.kanade.tachiyomi.animeextension.ar.witanime

import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.foursharedextractor.FourSharedExtractor
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.DotplayExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.GofileExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.VideaExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.VideasExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.WorkuploadExtractor
import eu.kanade.tachiyomi.animeextension.ar.witanime.extractors.YonaplayExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Source
abstract class WitAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    // The watch API allows 20 requests a minute; stay under that so resolving servers does not 429.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 15, period = 1.minutes, interval = 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    // The gate answers with a redirect to the hoster; it is read, not followed.
    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    override fun headersBuilder(): Headers.Builder {
        val builder = super.headersBuilder()
        // sec-ch-ua must name the same Chrome major version as the User-Agent.
        CHROME_VERSION_REGEX.find(builder.build()["User-Agent"].orEmpty())?.groupValues?.get(1)?.let { version ->
            builder.set("sec-ch-ua", "\"Google Chrome\";v=\"$version\", \"Not/A)Brand\";v=\"24\", \"Chromium\";v=\"$version\"")
        }
        return builder.set("Referer", "$baseUrl/")
    }

    private val watchSession by lazy { WatchSession() }

    private val preferences by getPreferencesLazy {
        // Carries over the quality picked before the site moved to quality tiers.
        getString(LEGACY_QUALITY_KEY, null)?.let { legacy ->
            val tier = when {
                legacy.toIntOrNull()?.let { it >= 1080 } == true -> "FHD"
                legacy == "720" -> "HD"
                else -> "SD"
            }
            edit().apply {
                if (!contains(PREF_QUALITY_KEY)) putString(PREF_QUALITY_KEY, tier)
                remove(LEGACY_QUALITY_KEY)
            }.apply()
        }
    }

    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val fourSharedExtractor by lazy { FourSharedExtractor(client) }
    private val mediaFireExtractor by lazy { MediaFireExtractor(client, headers) }
    private val yonaplayExtractor by lazy { YonaplayExtractor(client, headers) }
    private val dotplayExtractor by lazy { DotplayExtractor(client, headers) }
    private val videaExtractor by lazy { VideaExtractor(client, headers) }
    private val videasExtractor by lazy { VideasExtractor(client, headers) }
    private val gofileExtractor by lazy { GofileExtractor(client, headers) }
    private val workuploadExtractor by lazy { WorkuploadExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val googleDriveExtractor by lazy { GoogleDriveExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(page, getFilters())

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val data = client.get("$baseUrl/new-episodes?page=$page", jsonHeaders).parseAs<NewEpisodesDto>()
        val animes = Jsoup.parseBodyFragment(data.html, baseUrl).select("a[href*=/watch/]").mapNotNull { element ->
            val segments = element.absUrl("href").toHttpUrl().pathSegments
            val path = when {
                segments.getOrNull(1) == "movie" -> segments.getOrNull(2)?.let { "/movie/$it" }
                else -> segments.getOrNull(1)?.let { "/anime/$it" }
            } ?: return@mapNotNull null
            val title = element.selectFirst("h3")?.text() ?: return@mapNotNull null
            SAnime.create().apply {
                url = path
                this.title = title
                thumbnail_url = element.selectFirst("img")?.absUrl("src")
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, data.hasOlder)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return browse(page, filters)
        // The search page returns its best matches at once, without pages.
        val url = "$baseUrl/search".toHttpUrl().newBuilder().addQueryParameter("q", query).build()
        return AnimesPage(client.get(url).useAsJsoup().parseCards(), false)
    }

    private suspend fun browse(page: Int, filters: AnimeFilterList): AnimesPage {
        val listing = if (filters.firstInstanceOrNull<TypeFilter>()?.isMovie == true) "movies" else "browse"
        // /page/1 redirects to the bare listing and drops the query, so page 1 must not use it.
        val path = if (page == 1) listing else "$listing/page/$page"
        val url = "$baseUrl/$path".toHttpUrl().newBuilder().apply {
            filters.forEach { filter ->
                when (filter) {
                    is UriPartFilter -> filter.addTo(this)
                    is GenreFilter -> filter.addTo(this)
                    is YearFilter -> filter.state.trim().takeIf { it.isNotEmpty() }?.let { addQueryParameter("year", it) }
                    else -> {}
                }
            }
        }.build()
        val document = client.get(url).useAsJsoup()
        // Unfiltered pages link to the next page; filtered ones only have a Livewire button.
        val hasNextPage = document.selectFirst("a[rel=next], button[wire:click=nextPage]:not([disabled])") != null
        return AnimesPage(document.parseCards(), hasNextPage)
    }

    override fun getFilterList() = getFilters()

    private fun Document.parseCards(): List<SAnime> = select("div[data-preview-card] > a[href]").mapNotNull { element ->
        val title = element.selectFirst("h3")?.text() ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(element.absUrl("href"))
            this.title = title
            thumbnail_url = element.selectFirst("img")?.absUrl("src")
        }
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = animePage(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private suspend fun animePage(path: String): Document = try {
        client.get(baseUrl + path, CacheControl.FORCE_NETWORK).useAsJsoup()
    } catch (e: HttpException) {
        if (e.code != 404 || !path.startsWith("/anime/")) throw e
        // The old site had its movies under /anime/ too
        client.get(baseUrl + path.replaceFirst("/anime/", "/movie/"), CacheControl.FORCE_NETWORK).useAsJsoup()
    }

    private fun animeDetailsParse(document: Document, anime: SAnime): SAnime {
        val isMovie = document.location().toHttpUrl().pathSegments.first() == "movie"
        val info = document.select("div.grid > div:has(> span.text-neutral-400 + p)").associate {
            it.selectFirst("> span")!!.text() to it.selectFirst("> p")!!.text()
        }
        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst("h1")?.text() ?: anime.title
            thumbnail_url = document.selectFirst("img[src*=/posters/]")?.absUrl("src") ?: anime.thumbnail_url
            author = info["الاستوديو"]
            genre = document.select("h1 ~ div.flex-wrap > span.rounded-full").eachText().joinToString()
            status = when {
                isMovie -> SAnime.COMPLETED
                else -> parseStatus(document.selectFirst("h1 ~ div > span.bg-neutral-800")?.text())
            }
            // Unless its video isn't up yet
            if (isMovie && document.selectFirst(MOVIE_SELECTOR) != null) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            description = buildString {
                document.selectFirst("p.leading-relaxed")?.text()?.let { append(it) }
                document.selectFirst("h1 + p:not(.leading-relaxed)")?.text()?.let { append("\n\n").append("الاسم البديل: ").append(it) }
                info.filterKeys { it != "الاستوديو" }.forEach { (key, value) -> append("\n").append(key).append(": ").append(value) }
            }.trim()
            initialized = true
        }
    }

    private fun parseStatus(text: String?) = when (text) {
        "مستمر" -> SAnime.ONGOING
        "مكتمل" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> {
        // The first list is the detailed one; the second repeats it as numbers only.
        val episodes = document.selectFirst("div[data-episode-list]")?.select("a[href*=/watch/]")?.map { element ->
            SEpisode.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                val number = element.absUrl("href").substringAfterLast("/")
                episode_number = number.toFloatOrNull() ?: 0F
                name = "الحلقة $number"
                if (element.selectFirst("[data-episode-marks]:contains(فيلر)") != null) scanlator = "فيلر"
            }
        }
        if (!episodes.isNullOrEmpty()) return episodes.reversed()

        val movie = document.selectFirst(MOVIE_SELECTOR) ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                setUrlWithoutDomain(movie.absUrl("href"))
                name = "فيلم"
                episode_number = 1F
            },
        )
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val watchUrl = baseUrl + episode.url
        val page = withFallback(
            direct = { directPage(watchUrl) },
            webView = { watchSession.sources(watchUrl).let { WatchPage(it, it.csrfToken, webView = true) } },
        )
        val sources = page.sources

        // Anikku only starts, or falls back to, a lazy video that is marked preferred.
        fun hosters(entries: Map<String, List<SourceDto>>, download: Boolean, preferred: Boolean) = entries
            .flatMap { (quality, list) -> list.filter { TOKEN_REGEX.matches(it.token) && it.label.lowercase() !in UNSUPPORTED_SERVERS }.map { quality to it } }
            .groupBy { (_, source) -> serverName(source, download) }
            .map { (name, list) ->
                Hoster(
                    hosterName = name,
                    videoList = list.map { (quality, source) ->
                        Video(
                            videoTitle = "$name - $quality",
                            resolution = QUALITY_RESOLUTION[quality],
                            preferred = preferred,
                            internalData = TokenData(source.token, download, watchUrl, page.csrfToken, page.webView).toJsonString(),
                            initialized = false,
                        )
                    },
                )
            }

        val streams = hosters(sources.streams, download = false, preferred = true)
        return streams + hosters(sources.files, download = true, preferred = streams.isEmpty())
    }

    private class WatchPage(val sources: SourcesDto, val csrfToken: String, val webView: Boolean)

    private suspend fun directPage(watchUrl: String): WatchPage {
        val document = client.get(watchUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
            ?.takeIf { it.isNotEmpty() } ?: error("The episode page has no CSRF token")
        val sourcesUrl = SOURCES_REGEX.find(document.html())?.groupValues?.get(1)?.replace("\\/", "/")?.let { baseUrl + it }
            ?: (watchUrl.trimEnd('/') + "/sources")
        val sources = client.post(sourcesUrl, ajaxHeaders(watchUrl, csrfToken), EMPTY_BODY).parseAs<SourcesDto>()
        return WatchPage(sources, csrfToken, webView = false)
    }

    /**
     * Runs the request the way the user picked. By default the WebView only steps in when the site refuses the
     * direct request, not when it asks to slow down (429) or there is no connection: neither would go better there.
     */
    private suspend fun <T> withFallback(
        method: String = preferences.getString(PREF_METHOD_KEY, PREF_METHOD_DEFAULT)!!,
        direct: suspend () -> T,
        webView: suspend () -> T,
    ): T {
        if (method == METHOD_WEBVIEW) return webView()
        return try {
            direct()
        } catch (e: Exception) {
            if (e is CancellationException || e is IOException || (e as? HttpException)?.code == 429 || method == METHOD_DIRECT) throw e
            webView()
        }
    }

    private fun serverName(source: SourceDto, download: Boolean) = buildString {
        if (download) append(DOWNLOAD_PREFIX)
        append(source.label.replaceFirstChar { it.uppercase() })
        if (source.version == "dub") append(DUB_SUFFIX)
        if (source.lang != "jp") append(" [${source.lang.uppercase()}]")
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        // The preferred server must not win with a dub or another audio language while another server has the original
        return sortedWith(
            compareBy<Hoster> { DUB_SUFFIX in it.hosterName }
                .thenBy { LANGUAGE_REGEX.containsMatchIn(it.hosterName) }
                .thenByDescending { it.hosterName.providerName().equals(server, true) },
        )
    }

    /** The label that [serverName] was given, so that Videa doesn't match Videas. */
    private fun String.providerName() = removePrefix(DOWNLOAD_PREFIX).replace(LANGUAGE_REGEX, "").trim().removeSuffix(DUB_SUFFIX)

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    override fun List<Video>.sortVideos(): List<Video> {
        val limit = QUALITY_RESOLUTION[preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)] ?: Int.MAX_VALUE
        // The preferred quality, then the ones below it from high to low, then the ones above it from low to high
        val (within, above) = partition { (it.resolution ?: 0) <= limit }
        return within.sortedByDescending { it.resolution ?: 0 } + above.sortedBy { it.resolution }
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized) return video
        val data = video.internalData.parseAs<TokenData>()
        val kind = if (data.download) "download" else "stream"

        val webView = suspend { watchSession.hosterUrl(data.watchUrl, kind, data.token, data.csrfToken) }
        val method = preferences.getString(PREF_METHOD_KEY, PREF_METHOD_DEFAULT)!!
        val hosterUrl = withFallback(
            // A server list from the WebView means that the site refused the direct request, so don't try that again
            method = if (data.webView && method != METHOD_DIRECT) METHOD_WEBVIEW else method,
            direct = { directHosterUrl(data, kind) },
            webView = webView,
        )

        val videos = if ("yonaplay" in hosterUrl.toHttpUrl().host) {
            // Yonaplay is a server picker
            yonaplayExtractor.videosFromUrl(hosterUrl, video.resolution) { extractVideos(it, video.videoTitle) }
        } else {
            extractVideos(hosterUrl, video.videoTitle)
        }
        return videos.bestUpTo(video.resolution ?: Int.MAX_VALUE)?.let {
            it.copy(
                videoTitle = video.videoTitle,
                resolution = it.height() ?: video.resolution,
                initialized = true,
            )
        }
    }

    private fun Video.height(): Int? = resolution ?: RESOLUTION_REGEX.find(videoTitle)?.groupValues?.get(1)?.toInt()

    /** The best video that isn't above the quality tier the user picked, or else the closest one above it. */
    private fun List<Video>.bestUpTo(limit: Int): Video? = filter { (it.height() ?: 0) <= limit }.maxByOrNull { it.height() ?: 0 }
        ?: minByOrNull { it.height() ?: 0 }

    private suspend fun directHosterUrl(data: TokenData, kind: String): String {
        // Unlocks the token for this session; the gate then redirects to the hoster.
        client.post("$baseUrl/watch/$kind-source/${data.token}", ajaxHeaders(data.watchUrl, data.csrfToken), EMPTY_BODY).close()

        // The gate refuses requests that carry a Referer, as the site loads it with no-referrer.
        val request = Request.Builder()
            .url("$baseUrl/watch/$kind-gate/${data.token}")
            .headers(headers.newBuilder().removeAll("Referer").build())
            .build()
        return noRedirectClient.newCall(request).await().use { response ->
            response.header("Location")?.let { response.request.url.resolve(it)?.toString() }?.let { return it }
            if (!response.isSuccessful) throw HttpException(response.code)
            response.asJsoup().selectFirst("iframe[src], video[src], source[src]")?.absUrl("src")
                ?: error("The gate has no hoster link")
        }
    }

    private suspend fun hgcloudVideos(url: String, title: String): List<Video> {
        val vidHide = catching { vidHideExtractor.videosFromUrl(url) { quality -> "$title - $quality" } }
        if (!vidHide.isNullOrEmpty()) return vidHide
        return streamWishExtractor.videosFromUrl(url) { quality -> "$title - $quality" }
    }

    // The player page holds the direct link, escaped for HTML and JSON.
    private suspend fun pageVideos(url: String, title: String): List<Video> {
        val page = Parser.unescapeEntities(client.get(url, headers, CacheControl.FORCE_NETWORK).use { it.body.string() }, false)
            .replace("\\/", "/")
        val videoUrl = MP4_REGEX.find(page)?.value ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = title, headers = headers))
    }

    private suspend fun extractVideos(url: String, title: String): List<Video> {
        val host = url.toHttpUrl().host
        return when {
            "mega.nz" in host || "mega.co.nz" in host -> megaExtractor.videosFromUrl(url, "$title - ")
            "dotplay" in host -> dotplayExtractor.videosFromUrl(url, title)
            "videas." in host -> videasExtractor.videosFromUrl(url, title)
            "videa.hu" in host || "videakid.hu" in host -> videaExtractor.videosFromUrl(url, title)
            "mp4upload" in host -> mp4uploadExtractor.videosFromUrl(url, headers)
            "4shared" in host -> fourSharedExtractor.videosFromUrl(url, headers, title)
            "hgcloud" in host || "hglink" in host -> hgcloudVideos(url, title)
            "mediafire" in host -> mediaFireExtractor.videosFromUrl(url, title)
                .filterNot { ARCHIVE_REGEX.containsMatchIn(it.videoUrl) }
            "workupload" in host -> workuploadExtractor.videosFromUrl(url, title)
            "gofile.io" in host -> gofileExtractor.videosFromUrl(url, title)
            DOOD_REGEX.containsMatchIn(host) -> doodExtractor.videosFromUrl(url)
            "ok.ru" in host || "odnoklassniki" in host -> okruExtractor.videosFromUrl(url)
            "dailymotion" in host || "dai.ly" in host -> dailymotionExtractor.videosFromUrl(url)
            "uqload" in host -> uqloadExtractor.videosFromUrl(url)
            // The extractor adds YourUpload's own Referer
            "yourupload" in host -> yourUploadExtractor.videoFromUrl(url, headers.newBuilder().removeAll("Referer").build())
            "drive.google" in host -> GOOGLE_DRIVE_ID_REGEX.find(url)?.groupValues?.get(1)?.let { googleDriveExtractor.videosFromUrl(it, title) }.orEmpty()
            // Downloads link to the file page, which has the same id as the player page.
            "rakufy" in host -> pageVideos(url.replace("/f/", "/e/"), title)
            "soraplay" in host -> pageVideos(url, title)
            "streamtape" in host -> streamtapeExtractor.videosFromUrl(url)
            ".m3u8" in url -> playlistUtils.extractFromHls(url, "$baseUrl/", videoNameGen = { "$title - $it" })
            ARCHIVE_REGEX.containsMatchIn(url) -> emptyList()
            ".mp4" in url || ".mkv" in url -> listOf(Video(videoUrl = url, videoTitle = title, headers = headers))
            else -> universalExtractor.videosFromUrl(url, headers, prefix = "$title - ")
        }
    }

    private suspend fun <T> catching(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private val jsonHeaders by lazy {
        headers.newBuilder().set("Accept", "application/json").build()
    }

    private fun ajaxHeaders(referer: String, csrfToken: String) = headers.newBuilder()
        .set("Accept", "application/json")
        .set("Referer", referer)
        .set("Origin", baseUrl)
        .set("X-CSRF-TOKEN", csrfToken)
        .build()

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // Reading them carries over the old quality, before the new setting is shown
        preferences
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "الجودة المفضلة",
            summary = "%s",
            entries = listOf("4K", "1080p (FHD)", "720p (HD)", "480p (SD)"),
            entryValues = listOf("4K", "FHD", "HD", "SD"),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "السيرفر المفضل",
            summary = "%s",
            entries = listOf("Videa", "Yonaplay", "Hgcloud", "Mp4upload", "Mega"),
            entryValues = listOf("Videa", "Yonaplay", "Hgcloud", "Mp4upload", "Mega"),
        )
        screen.addListPreference(
            key = PREF_METHOD_KEY,
            default = PREF_METHOD_DEFAULT,
            title = "طريقة تحميل السيرفرات",
            summary = "%s",
            entries = listOf("تلقائي", "مباشر فقط", "WebView فقط"),
            entryValues = listOf(METHOD_AUTO, METHOD_DIRECT, METHOD_WEBVIEW),
        )
    }

    companion object {
        private const val MOVIE_SELECTOR = "a[href*=/watch/movie/]"
        private val CHROME_VERSION_REGEX = Regex("""Chrome/(\d+)""")
        private val EMPTY_BODY = ByteArray(0).toRequestBody()
        private val SOURCES_REGEX = Regex("""sourcesUrl:\s*'([^']+)'""")
        private val TOKEN_REGEX = Regex("""[a-f0-9]{64}""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val DOOD_REGEX = Regex("""dood|ds2play|d000d""")

        // Only as the last extension: episode.rar.mp4 is a video
        private val ARCHIVE_REGEX = Regex("""\.(?:zip|rar|7z)(?!\.?\w)""", RegexOption.IGNORE_CASE)
        private val MP4_REGEX = Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""")
        private val GOOGLE_DRIVE_ID_REGEX = Regex("""(?:/d/|[?&]id=)([\w-]+)""")

        private const val DOWNLOAD_PREFIX = "تحميل: "
        private const val DUB_SUFFIX = " (مدبلج)"
        private val LANGUAGE_REGEX = Regex("""\[[A-Z]+\]$""")

        // Download hosts without an extractor
        private val UNSUPPORTED_SERVERS = setOf("linkbox", "transfer")
        private val QUALITY_RESOLUTION = mapOf("4K" to 2160, "FHD" to 1080, "HD" to 720, "SD" to 480)

        private const val LEGACY_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "FHD"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Videa"

        private const val PREF_METHOD_KEY = "pref_method"
        private const val METHOD_AUTO = "auto"
        private const val METHOD_DIRECT = "direct"
        private const val METHOD_WEBVIEW = "webview"
        private const val PREF_METHOD_DEFAULT = METHOD_AUTO
    }
}
