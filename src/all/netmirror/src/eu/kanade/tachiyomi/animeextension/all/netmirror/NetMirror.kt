package eu.kanade.tachiyomi.animeextension.all.netmirror

import android.app.Application
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import extensions.utils.Source
import extensions.utils.UrlUtils
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.network.get
import keiyoushi.source.model.VideoThumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 12; RMX2117 Build/SP1A.210812.016; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/147.0.7727.55 Mobile Safari/537.36 /OS.Gatu v3.0"
private const val APP_REQUESTED_WITH = "app.netmirror.netmirrornew"
private const val BASE_URL = "https://net52.cc"
private const val NEWTV_OTP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.Gatu v1.0"
private const val NEWTV_PLAYER_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.GatuNewTV v1.0"
private const val NEWTV_REQUESTED_WITH = "NetmirrorNewTV v1.0"
private const val NEWTV_DEFAULT_API_BASE = "https://tv.imgcdn.kim"

class NetMirror : AnimeSourceFactory {
    override fun createSources(): List<AnimeSource> = listOf(
        CNCVerseSource("Netflix", "nf", "", 5181466391484419888L),
        CNCVerseSource("Prime Video", "pv", "", 5181466391484419889L),
        CNCVerseSource("Hotstar", "hs", "", 5181466391484419890L),
        CNCVerseSource("Disney", "dp", "disney", 5181466391484419891L),
        CNCVerseSource("Marvel", "dp", "marvel", 5181466391484419892L),
        CNCVerseSource("Star Wars", "dp", "starwars", 5181466391484419893L),
        CNCVerseSource("Pixar", "dp", "pixar", 5181466391484419894L),
    )
}

class CNCVerseSource(
    override val name: String,
    private val ott: String,
    private val studio: String,
    override val id: Long,
) : Source() {

    override val baseUrl = BASE_URL
    override val lang = "all"
    override val supportsLatest = false

    private val mobileHomeUrl: String
        get() = "$baseUrl/mobile/home?app=1"

    private val ottPath: String
        get() = when (ott) {
            "nf" -> ""
            "pv" -> "pv"
            else -> "hs"
        }

    private fun getPosterUrl(id: String): String = when (ott) {
        "nf" -> "https://imgcdn.kim/poster/v/$id.jpg"
        "pv" -> "https://imgcdn.kim/pv/v/$id.jpg"
        else -> "https://imgcdn.kim/hs/v/$id.jpg"
    }

    /**
     * Cookie header for site requests: this source's own bypass cookie **plus** whatever the
     * app's cookie jar holds for the host — notably the `cf_clearance` that
     * [CloudflareInterceptor] solved. Replacing the header outright would throw the clearance
     * away and force a fresh WebView challenge on literally every request.
     */
    private fun siteCookieHeader(url: HttpUrl, cookieVal: String): String {
        val parts = mutableListOf<String>()
        if (cookieVal.isNotEmpty()) parts.add("t_hash_t=$cookieVal")
        parts.add("ott=$ott")
        parts.add("hd=on")
        if (studio.isNotEmpty()) parts.add("studio=$studio")
        network.client.cookieJar.loadForRequest(url)
            .filter { cookie -> parts.none { it.startsWith("${cookie.name}=") } }
            .forEach { cookie -> parts.add("${cookie.name}=${cookie.value}") }
        return parts.joinToString("; ")
    }

    private fun mediaCookieHeader(url: HttpUrl): String {
        val parts = mutableListOf("hd=on")
        network.client.cookieJar.loadForRequest(url)
            .filter { cookie -> cookie.name != "hd" }
            .forEach { cookie -> parts.add("${cookie.name}=${cookie.value}") }
        return parts.joinToString("; ")
    }

    /** True when a response is an HTML page (verification/ad wall) instead of expected JSON. */
    private fun isHtmlResponse(response: Response): Boolean {
        if (response.header("Content-Type").orEmpty().contains("html", ignoreCase = true)) return true
        return try {
            response.peekBody(256).string().trimStart().startsWith("<")
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Determines whether the server returned the verification / ad wall instead of real content.
     * For HTML pages like /mobile/home, HTML is expected and only rejected if it lacks content trays
     * or contains the ad wall prompt ("We Need Support").
     * For .php API endpoints (search.php, post.php, playlist.php, episodes.php), HTML or error tokens
     * mean the session was rejected since genuine JSON was expected.
     */
    private fun isVerificationWall(url: String, response: Response): Boolean {
        if (response.code == 302 || response.request.url.toString().contains("verify")) {
            return true
        }
        val peek = try {
            response.peekBody(32768).string()
        } catch (e: Exception) {
            ""
        }
        if (url.contains("/mobile/home")) {
            if (peek.contains("<title>Home - Android Mobile</title>", ignoreCase = true) ||
                peek.contains("tray-container") ||
                peek.contains("<article")
            ) {
                return false
            }
            return true
        }
        if (url.contains(".php")) {
            if (isHtmlResponse(response) ||
                peek.contains("Invalid User", ignoreCase = true) ||
                peek.contains("in=unknown::db")
            ) {
                return true
            }
            return false
        }
        return false
    }

    override val client: OkHttpClient = network.client.newBuilder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            if (!url.contains("net52.cc") && !url.contains("net11.cc")) {
                return@addInterceptor chain.proceed(request)
            }

            val refererUrl = if (url.contains("/mobile/")) mobileHomeUrl else "$baseUrl/home"
            var cookieVal = getBypassCookie()
            var response = chain.proceed(
                request.newBuilder()
                    .header("Cookie", siteCookieHeader(request.url, cookieVal))
                    .header("Referer", refererUrl)
                    .build(),
            )

            // Retry once if the response hit the verification / ad wall
            val rejected = isVerificationWall(url, response)
            if (rejected) {
                response.close()
                clearBypassCookie()
                cookieVal = getBypassCookie(force = true)
                if (cookieVal.isEmpty()) {
                    throw java.io.IOException("NetMirror: Failed to acquire bypass cookie")
                }
                response = chain.proceed(
                    request.newBuilder()
                        .header("Cookie", siteCookieHeader(request.url, cookieVal))
                        .header("Referer", refererUrl)
                        .build(),
                )
                if (isVerificationWall(url, response)) {
                    response.close()
                    clearBypassCookie()
                    throw java.io.IOException("NetMirror: Ad verification wall not cleared after cookie refresh")
                }
            }
            response
        }
        .addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            if (url.contains(".m3u8") || url.contains(".vtt")) {
                val existingCookie = request.header("Cookie")
                val cookie = if (!existingCookie.isNullOrEmpty()) {
                    existingCookie
                } else {
                    mediaCookieHeader(request.url)
                }
                return@addInterceptor chain.proceed(
                    request.newBuilder()
                        .header("Cookie", cookie)
                        .build(),
                )
            }
            chain.proceed(request)
        }
        .addInterceptor(CloudflareInterceptor(network.client, DEFAULT_USER_AGENT))
        .build()

    override fun headersBuilder(): okhttp3.Headers.Builder = super.headersBuilder()
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
        .set("Accept-Language", "en-IN,en-US;q=0.9,en;q=0.8")
        .set("Cache-Control", "max-age=0")
        .set("Connection", "keep-alive")
        .set("sec-ch-ua", "\"Not(A:Brand\";v=\"8\", \"Chromium\";v=\"144\", \"Android WebView\";v=\"144\"")
        .set("sec-ch-ua-mobile", "?0")
        .set("sec-ch-ua-platform", "\"Android\"")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-User", "?1")
        .set("Upgrade-Insecure-Requests", "1")
        .set("User-Agent", DEFAULT_USER_AGENT)
        .set("X-Requested-With", "XMLHttpRequest")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/mobile/home?app=1", headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = org.jsoup.Jsoup.parse(response.body.string())
        val animeList = mutableListOf<SAnime>()
        val articles = document.select(".tray-container article, #top10 .top10-post")
        for (element in articles) {
            val id = element.selectFirst("a")?.attr("data-post")
                ?: element.attr("data-post")
                ?: continue
            if (id.isEmpty()) continue

            val title = element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: element.selectFirst("img")?.attr("title")?.takeIf { it.isNotBlank() }
                ?: element.selectFirst("a")?.attr("title")?.takeIf { it.isNotBlank() }
                ?: element.selectFirst(".card-title")?.text()?.takeIf { it.isNotBlank() }
                ?: element.selectFirst("h3")?.text()?.takeIf { it.isNotBlank() }
                ?: ""

            val img = element.selectFirst("img")
            val thumbnail = img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: getPosterUrl(id)

            val anime = SAnime.create().apply {
                this.title = title
                this.url = id
                this.thumbnail_url = thumbnail
            }
            animeList.add(anime)
        }
        return AnimesPage(animeList.distinctBy { it.url }, false)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request = popularAnimeRequest(page)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = if (ottPath.isEmpty()) "search.php" else "$ottPath/search.php"
        return GET("$baseUrl/mobile/$path?s=$encodedQuery&t=${System.currentTimeMillis() / 1000}", headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val json = response.body.string()
        val jsonObject = JSONObject(json)
        val searchResult = jsonObject.optJSONArray("searchResult") ?: return AnimesPage(emptyList(), false)
        val animeList = mutableListOf<SAnime>()
        for (i in 0 until searchResult.length()) {
            val item = searchResult.getJSONObject(i)
            val id = item.optString("id")
            val title = item.optString("t")
            if (id.isNotEmpty()) {
                val anime = SAnime.create()
                anime.title = title
                anime.url = id
                anime.thumbnail_url = getPosterUrl(id)
                animeList.add(anime)
            }
        }
        return AnimesPage(animeList, false)
    }

    // =========================== Anime Details ============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val path = if (ottPath.isEmpty()) "post.php" else "$ottPath/post.php"
        return GET("$baseUrl/mobile/$path?id=${anime.url}&t=${System.currentTimeMillis() / 1000}", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val json = response.body.string()
        val data = JSONObject(json)
        val anime = SAnime.create()
        anime.title = data.optString("title")

        val genreVal = data.optString("genre")
        if (genreVal.isNotEmpty()) {
            anime.genre = genreVal.split(",").joinToString { it.trim() }
        }

        anime.author = data.optString("director").ifEmpty { data.optString("cast") }
        anime.status = SAnime.UNKNOWN

        val desc = StringBuilder()
        data.optString("desc").takeIf { it.isNotEmpty() }?.let {
            desc.append(it).append("\n\n")
        }
        val details = mutableListOf<String>()
        data.optString("year").takeIf { it.isNotEmpty() }?.let {
            details.add("Year: $it")
        }
        data.optString("ua").takeIf { it.isNotEmpty() }?.let {
            details.add("Age Rating: $it")
        }
        data.optString("runtime").takeIf { it.isNotEmpty() }?.let {
            details.add("Runtime: $it")
        }
        data.optString("match").takeIf { it.isNotEmpty() }?.let {
            details.add("Rating: $it")
        }
        if (details.isNotEmpty()) {
            desc.append(details.joinToString("\n"))
        }
        anime.description = desc.toString()

        val id = response.request.url.queryParameter("id") ?: ""
        anime.thumbnail_url = getPosterUrl(id)
        return anime
    }

    // =========================== Related Anime ============================

    override fun relatedAnimeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun relatedAnimeListParse(response: Response): List<SAnime> {
        val currentId = response.request.url.queryParameter("id") ?: ""
        val data = runCatching { JSONObject(response.body.string()) }.getOrNull() ?: return emptyList()
        val suggest = data.optJSONArray("suggest") ?: return emptyList()

        val seen = mutableSetOf<String>()
        if (currentId.isNotEmpty()) seen.add(currentId)

        val candidates = mutableListOf<Pair<String, String>>()
        for (i in 0 until suggest.length()) {
            val obj = suggest.optJSONObject(i) ?: continue
            val sid = obj.optString("id").trim()
            if (sid.isEmpty() || !seen.add(sid)) continue
            candidates.add(sid to obj.optString("title").trim())
            if (candidates.size >= 12) break
        }
        if (candidates.isEmpty()) return emptyList()

        val path = if (ottPath.isEmpty()) "post.php" else "$ottPath/post.php"
        val ts = System.currentTimeMillis() / 1000
        return runBlocking(Dispatchers.IO) {
            candidates.map { (sid, existingTitle) ->
                async {
                    val title = existingTitle.ifEmpty {
                        runCatching {
                            client.newCall(GET("$baseUrl/mobile/$path?id=$sid&t=$ts", headers)).execute().use { resp ->
                                if (!resp.isSuccessful) return@use ""
                                JSONObject(resp.body.string()).optString("title").trim()
                            }
                        }.getOrDefault("")
                    }
                    if (title.isEmpty()) return@async null
                    SAnime.create().apply {
                        url = sid
                        this.title = title
                        thumbnail_url = getPosterUrl(sid)
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val json = response.body.string()
        val data = JSONObject(json)
        val episodes = mutableListOf<SEpisode>()
        val episodesArray = data.optJSONArray("episodes")
        val isMovie = episodesArray == null || episodesArray.length() == 0 || episodesArray.isNull(0)

        val id = response.request.url.queryParameter("id") ?: ""

        if (isMovie) {
            val sEpisode = SEpisode.create()
            sEpisode.name = "Movie"
            sEpisode.episode_number = 1.0f
            sEpisode.url = id
            episodes.add(sEpisode)
        } else {
            for (i in 0 until episodesArray.length()) {
                if (episodesArray.isNull(i)) continue
                val ep = episodesArray.getJSONObject(i)
                val epId = ep.optString("id")
                val epTitle = ep.optString("t")
                val epNumStr = ep.optString("ep").replace("E", "")
                val epNum = epNumStr.toFloatOrNull() ?: 1.0f
                val seasonStr = ep.optString("s").replace("S", "")

                val sEpisode = SEpisode.create()
                sEpisode.name = "S$seasonStr E$epNum - $epTitle"
                sEpisode.url = epId
                sEpisode.episode_number = epNum
                episodes.add(sEpisode)
            }

            val nextPageShow = data.optInt("nextPageShow", 0)
            if (nextPageShow == 1) {
                val nextPageSeason = data.optString("nextPageSeason")
                episodes.addAll(getEpisodes(id, nextPageSeason, 2))
            }

            val seasonsArray = data.optJSONArray("season")
            if (seasonsArray != null) {
                for (i in 0 until seasonsArray.length() - 1) {
                    val seasonObj = seasonsArray.getJSONObject(i)
                    val seasonId = seasonObj.optString("id")
                    episodes.addAll(getEpisodes(id, seasonId, 1))
                }
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    private fun getEpisodes(eid: String, sid: String, page: Int): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        var pg = page
        while (true) {
            val path = if (ottPath.isEmpty()) "episodes.php" else "$ottPath/episodes.php"
            val url = "$baseUrl/mobile/$path?s=$sid&series=$eid&t=${System.currentTimeMillis() / 1000}&page=$pg"
            val request = GET(url, headers)
            val response = try {
                client.newCall(request).execute()
            } catch (e: Exception) {
                break
            }
            if (!response.isSuccessful) break
            val json = response.body.string()
            val jsonObj = try {
                JSONObject(json)
            } catch (e: Exception) {
                break
            }
            val epsArray = jsonObj.optJSONArray("episodes") ?: break
            if (epsArray.length() == 0) break

            for (i in 0 until epsArray.length()) {
                if (epsArray.isNull(i)) continue
                val ep = epsArray.getJSONObject(i)
                val epId = ep.optString("id")
                val epTitle = ep.optString("t")
                val epNumStr = ep.optString("ep").replace("E", "")
                val epNum = epNumStr.toFloatOrNull() ?: 1.0f
                val seasonStr = ep.optString("s").replace("S", "")

                val sEpisode = SEpisode.create()
                sEpisode.name = "S$seasonStr E$epNum - $epTitle"
                sEpisode.url = epId
                sEpisode.episode_number = epNum
                episodes.add(sEpisode)
            }
            if (jsonObj.optInt("nextPageShow", 0) == 0) break
            pg++
        }
        return episodes
    }

    // ============================ Video Links =============================

    /*
     * NetMirror publishes per-episode streams through the mobile playlist endpoint
     * (`/mobile/playlist.php`, `/mobile/pv/playlist.php`, `/mobile/hs/playlist.php`) — the same
     * endpoint the reference "CNC Verse Mobile" plugin uses.
     *
     * NetMirror requires a valid `t_hash_t` session cookie to generate genuine playback tokens.
     * Without it, `playlist.php` generates `/mobile/hls/<id>.m3u8?in=unknown::db`, which returns
     * HTTP 404 Apache Not Found on NetMirror's CDN.
     *
     * The bypass flow scrapes `data-addhash` from `mobile/home?app=1`, pings `userver.net52.cc`,
     * and polls `mobile/verify2.php` until the server-side ad verification timer settles with
     * `{"statusup":"All Done"}` and issues the 12-hour `t_hash_t` cookie.
     */

    private fun videoListHeaders(): Headers = headers.newBuilder()
        .set("Accept", "*/*")
        .set("Referer", mobileHomeUrl)
        .set("User-Agent", DEFAULT_USER_AGENT)
        .set("X-Requested-With", APP_REQUESTED_WITH)
        .set("Sec-Fetch-Dest", "empty")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Site", "same-origin")
        .removeAll("Sec-Fetch-User")
        .removeAll("Upgrade-Insecure-Requests")
        .build()

    private fun videoListUrl(episode: SEpisode): String {
        val path = if (ottPath.isEmpty()) "playlist.php" else "$ottPath/playlist.php"
        // IMPORTANT: never read episode.name here. The hoster flow (Source.getVideoList(hoster))
        // constructs SEpisode with only `url` set, and `name` is lateinit — reading it throws
        // UninitializedPropertyAccessException before any request is made ("No available videos").
        // playlist.php only needs the id; verified live: id, id+tm, and id+t+tm all return
        // identical valid playlists.
        return "$baseUrl/mobile/$path?id=${episode.url}&tm=${System.currentTimeMillis() / 1000}"
    }

    override fun videoListRequest(episode: SEpisode): Request = GET(videoListUrl(episode), videoListHeaders())

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val newTvVideos = withContext(Dispatchers.IO) { fetchNewTvVideos(episode.url) }
        if (newTvVideos.isNotEmpty()) return newTvVideos

        return try {
            val request = videoListRequest(episode)
            val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
            videoListParse(response)
        } catch (e: Throwable) {
            emptyList()
        }
    }

    override fun videoListParse(response: Response): List<Video> {
        val requestUrl = response.request.url.toString()
        val rawBody = response.body.string()
        var playlist = parsePlaylist(rawBody)

        if (playlist == null) {
            clearBypassCookie()
            getBypassCookie(force = true)
            playlist = try {
                client.newCall(GET(requestUrl, videoListHeaders())).execute().use { retry ->
                    val retryBody = retry.body.string()
                    parsePlaylist(retryBody)
                }
            } catch (e: Exception) {
                null
            }
        }

        if (playlist == null) {
            val reason = if (rawBody.contains("in=unknown::db")) "invalid session token" else "non-JSON body"
            displayToast("NetMirror: no playlist (HTTP ${response.code}, len=${rawBody.length}, $reason)")
            return emptyList()
        }

        return buildVideos(playlist)
    }

    private fun parsePlaylist(body: String): JSONArray? = try {
        if (body.contains("in=unknown::db")) {
            null
        } else {
            JSONArray(body).takeIf { it.length() > 0 }
        }
    } catch (e: Exception) {
        null
    }

    private fun buildVideos(playlist: JSONArray): List<Video> {
        val cookieHeader = buildString {
            val cookieVal = getBypassCookie()
            if (cookieVal.isNotEmpty()) {
                append("t_hash_t=$cookieVal; ")
            }
            append("ott=$ott; hd=on")
            if (studio.isNotEmpty()) {
                append("; studio=$studio")
            }
        }

        val sources = mutableListOf<Pair<String, String>>()
        val subtitleTracks = mutableListOf<Track>()
        var thumbnailUrl: String? = null

        for (i in 0 until playlist.length()) {
            val item = playlist.optJSONObject(i) ?: continue

            item.optJSONArray("sources")?.let { array ->
                for (j in 0 until array.length()) {
                    val source = array.optJSONObject(j) ?: continue
                    val file = source.optString("file").replace("\\", "")
                    if (file.isEmpty()) continue
                    val sourceUrl = UrlUtils.fixUrl(file, baseUrl)
                    if (sources.none { it.second == sourceUrl }) {
                        sources.add(source.optString("label") to sourceUrl)
                    }
                }
            }

            item.optJSONArray("tracks")?.let { array ->
                for (j in 0 until array.length()) {
                    val track = array.optJSONObject(j) ?: continue
                    val kind = track.optString("kind")
                    val file = track.optString("file").replace("\\", "")
                    val trackUrl = UrlUtils.fixUrl(file, baseUrl)
                    if (trackUrl.isEmpty()) continue
                    if (kind.equals("thumbnails", true)) {
                        if (thumbnailUrl == null) thumbnailUrl = trackUrl
                    } else if (kind.equals("captions", true)) {
                        if (subtitleTracks.none { it.url == trackUrl }) {
                            subtitleTracks.add(Track(trackUrl, track.optString("label").ifEmpty { "Subtitle" }))
                        }
                    }
                }
            }
        }

        if (sources.isEmpty()) {
            displayToast("NetMirror: playlist contained no sources (${playlist.length()} items)")
            return emptyList()
        }

        val thumbInternalData = thumbnailUrl?.let { "$THUMBNAILS_PREFIX$it" }.orEmpty()

        for ((label, sourceUrl) in sources) {
            val host = runCatching { java.net.URI(sourceUrl).host }.getOrNull() ?: "?"
        }

        val playlistUtils = PlaylistUtils(client, headers)

        val masterHeadersGen: (Headers, String) -> Headers = { baseHeaders, ref ->
            playlistUtils.generateMasterHeaders(baseHeaders, ref).newBuilder()
                .set("Cookie", cookieHeader)
                .set("User-Agent", DEFAULT_USER_AGENT)
                .set("X-Requested-With", APP_REQUESTED_WITH)
                .set("Referer", mobileHomeUrl)
                .set("Accept", "*/*")
                .build()
        }

        val videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, ref, _ ->
            playlistUtils.generateMasterHeaders(baseHeaders, ref).newBuilder()
                .set("Cookie", cookieHeader)
                .set("User-Agent", DEFAULT_USER_AGENT)
                .set("X-Requested-With", APP_REQUESTED_WITH)
                .set("Referer", mobileHomeUrl)
                .set("Accept", "*/*")
                .build()
        }

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()

        for ((label, sourceUrl) in sources) {
            val qualityParam = QUALITY_PARAM_REGEX.find(sourceUrl)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
            val fallbackName = qualityParam ?: label.ifEmpty { "Video" }

            val extracted = try {
                playlistUtils.extractFromHls(
                    playlistUrl = sourceUrl,
                    referer = mobileHomeUrl,
                    masterHeadersGen = masterHeadersGen,
                    videoHeadersGen = videoHeadersGen,
                    videoNameGen = { quality -> if (quality == "Video") fallbackName else quality },
                    subtitleList = subtitleTracks,
                )
            } catch (e: Exception) {
                emptyList()
            }

            val expanded = extracted.ifEmpty {
                listOf(
                    Video(
                        videoUrl = sourceUrl,
                        videoTitle = fallbackName,
                        headers = videoHeadersGen(headers, mobileHomeUrl, sourceUrl),
                        resolution = qualityParam?.let { RESOLUTION_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() },
                        subtitleTracks = subtitleTracks,
                        internalData = thumbInternalData,
                    ),
                )
            }

            for (video in expanded) {
                if (isDecoyVideoUrl(video.videoUrl)) continue
                if (!seen.add(IN_PARAM_REGEX.replace(video.videoUrl, ""))) continue
                videos.add(
                    Video(
                        videoUrl = video.videoUrl,
                        videoTitle = video.videoTitle,
                        headers = video.headers,
                        resolution = RESOLUTION_REGEX.find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull(),
                        subtitleTracks = video.subtitleTracks,
                        audioTracks = video.audioTracks,
                        internalData = thumbInternalData,
                    ),
                )
            }
        }

        val result = videos.sortVideos()
        return result
    }

    private fun isDecoyVideoUrl(url: String): Boolean = url.contains("in=unknown::db") || url.contains("/files/220884/")

    /**
     * Primary playback via CNC Verse's NewTV API (`/checknewtv.php` -> `/newtv/otp.php` ->
     * `/newtv/player.php`), which avoids the 10-minute decoy streams returned by `/mobile/playlist.php`.
     */
    private fun fetchNewTvVideos(episodeId: String): List<Video> {
        if (episodeId.isBlank()) return emptyList()
        return try {
            val apiBase = resolveNewTvApiBase()
            var token = getNewTvUserToken(apiBase, forceRefresh = false)
            if (token.isEmpty()) return emptyList()

            val newTvOtt = if (ott == "dp") "hs" else ott
            var (videoLink, playerReferer) = queryNewTvPlayer(apiBase, episodeId, newTvOtt, token)
            if (videoLink.isEmpty()) {
                token = getNewTvUserToken(apiBase, forceRefresh = true)
                if (token.isNotEmpty()) {
                    val retryResult = queryNewTvPlayer(apiBase, episodeId, newTvOtt, token)
                    videoLink = retryResult.first
                    playerReferer = retryResult.second
                }
            }
            if (videoLink.isEmpty() || isDecoyVideoUrl(videoLink)) return emptyList()

            val effectiveReferer = playerReferer.ifBlank { BASE_URL }
            val newTvHeaders = Headers.Builder()
                .set("Accept", "*/*")
                .set("Referer", effectiveReferer)
                .set("Origin", effectiveReferer.trimEnd('/'))
                .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                .build()

            val playlistUtils = PlaylistUtils(network.client, newTvHeaders)
            val masterHeadersGen: (Headers, String) -> Headers = { baseHeaders, _ ->
                baseHeaders.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", effectiveReferer)
                    .set("Origin", effectiveReferer.trimEnd('/'))
                    .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                    .set("X-Requested-With", NEWTV_REQUESTED_WITH)
                    .build()
            }
            val videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, _, _ ->
                baseHeaders.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", effectiveReferer)
                    .set("Origin", effectiveReferer.trimEnd('/'))
                    .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                    .build()
            }

            val extracted = try {
                playlistUtils.extractFromHls(
                    playlistUrl = videoLink,
                    referer = effectiveReferer,
                    masterHeadersGen = masterHeadersGen,
                    videoHeadersGen = videoHeadersGen,
                )
            } catch (e: Exception) {
                emptyList()
            }

            val epInternalData = "$EPISODE_PREFIX$episodeId"
            val normalized = extracted
                .filterNot { isDecoyVideoUrl(it.videoUrl) }
                .map { video ->
                    val vttSubtitles = video.subtitleTracks
                        .map { track ->
                            val normalizedUrl = if (track.url.contains("subscdn.top/subs/") && track.url.endsWith(".m3u8")) {
                                track.url.removeSuffix(".m3u8") + ".vtt"
                            } else {
                                track.url
                            }
                            Track(normalizedUrl, track.lang)
                        }
                        .distinctBy { it.url }

                    Video(
                        videoUrl = video.videoUrl,
                        videoTitle = video.videoTitle,
                        headers = video.headers,
                        resolution = RESOLUTION_REGEX.find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull(),
                        subtitleTracks = vttSubtitles,
                        audioTracks = video.audioTracks,
                        internalData = epInternalData,
                    )
                }

            val videos = normalized.ifEmpty {
                listOf(
                    Video(
                        videoUrl = videoLink,
                        videoTitle = "Auto",
                        headers = newTvHeaders,
                        internalData = epInternalData,
                    ),
                )
            }
            videos.sortVideos()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun queryNewTvPlayer(
        apiBase: String,
        episodeId: String,
        ottValue: String,
        token: String,
    ): Pair<String, String> {
        val request = Request.Builder()
            .url("$apiBase/newtv/player.php?id=$episodeId")
            .header("Accept", "application/json, text/plain, */*")
            .header("Cache-Control", "no-cache, no-store, must-revalidate")
            .header("Pragma", "no-cache")
            .header("Expires", "0")
            .header("Ott", ottValue)
            .header("Usertoken", token)
            .header("User-Agent", NEWTV_PLAYER_USER_AGENT)
            .header("X-Requested-With", NEWTV_REQUESTED_WITH)
            .build()

        return newTvClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use "" to ""
            val body = resp.body.string()
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return@use "" to ""
            val videoLink = obj.optString("video_link").replace("\\", "").trim()
            val referer = obj.optString("referer").replace("\\", "").trim()
            videoLink to referer
        }
    }

    @Volatile
    private var imageTileHeaders = emptyMap<String, Headers>()

    @AnimiruOnly
    override suspend fun getVideoThumbnails(video: Video): ThumbnailInfo? = withContext(Dispatchers.IO) {
        val internal = video.internalData
        val vttUrl = when {
            internal.startsWith(THUMBNAILS_PREFIX) -> internal.removePrefix(THUMBNAILS_PREFIX)

            internal.startsWith(EPISODE_PREFIX) -> {
                val epId = internal.removePrefix(EPISODE_PREFIX)
                val path = if (ottPath.isEmpty()) "playlist.php" else "$ottPath/playlist.php"
                val playlistUrl = "$baseUrl/mobile/$path?id=$epId&tm=${System.currentTimeMillis() / 1000}"
                val playlist = runCatching {
                    client.newCall(GET(playlistUrl, videoListHeaders())).execute().use { resp ->
                        if (!resp.isSuccessful) null else parsePlaylist(resp.body.string())
                    }
                }.getOrNull() ?: return@withContext null
                extractThumbnailUrl(playlist) ?: return@withContext null
            }

            else -> return@withContext null
        }

        val httpUrl = vttUrl.toHttpUrlOrNull() ?: return@withContext null
        val thumbnails = runCatching {
            VideoThumbnails.fromVtt(client.get(httpUrl, headers))
        }.getOrNull() ?: return@withContext null
        imageTileHeaders = thumbnails.headers?.let { tileHeaders ->
            thumbnails.imageUrls.associateWith { tileHeaders }
        }.orEmpty()
        ThumbnailInfo(
            tileInfo = thumbnails.tiles.map { TileInfo(it.imageIndex, it.timeMs, it.x, it.y, it.width, it.height) },
            imageTileUrls = thumbnails.imageUrls,
        )
    }

    @AnimiruOnly
    override suspend fun getImageTile(url: String): Bitmap? = withContext(Dispatchers.IO) {
        val tileHeaders = imageTileHeaders[url] ?: headers
        runCatching {
            client.get(url, tileHeaders).use { BitmapFactory.decodeStream(it.body.byteStream()) }
        }.getOrNull()
    }

    private fun extractThumbnailUrl(playlist: JSONArray): String? {
        for (i in 0 until playlist.length()) {
            val tracks = playlist.optJSONObject(i)?.optJSONArray("tracks") ?: continue
            for (j in 0 until tracks.length()) {
                val track = tracks.optJSONObject(j) ?: continue
                if (track.optString("kind").equals("thumbnails", true)) {
                    val file = track.optString("file").replace("\\", "")
                    val trackUrl = UrlUtils.fixUrl(file, baseUrl)
                    if (trackUrl.isNotEmpty()) return trackUrl
                }
            }
        }
        return null
    }

    override fun videoUrlParse(response: Response): String = throw UnsupportedOperationException()

    // ============================== Preferences ===========================

    override fun setupPreferenceScreen(screen: androidx.preference.PreferenceScreen) {
        androidx.preference.ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p")
            setDefaultValue("1080p")
            summary = "%s"
        }.also(screen::addPreference)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "1080p") ?: "1080p"
        return sortedWith(
            compareBy { video ->
                val videoQuality = video.videoTitle
                if (videoQuality.contains(quality)) {
                    0
                } else {
                    1
                }
            },
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    companion object {
        private val ADDHASH_REGEX = Regex("""data-addhash="([^"]+)"""")
        private val QURY_REGEX = Regex("""(?:var\s+)?Qury\s*=\s*["']([^"']+)["']""")
        private val VSITE_REGEX = Regex("""(?:var\s+)?Vsite2\s*=\s*["']([^"']+)["']""")
        private val MSITE_REGEX = Regex("""var\s+Msite\s*=\s*([^;]+);""")
        private val MSITE_VSITE_REGEX = Regex("""\s*\+?\s*Vsite2\s*\+?\s*""")
        private val QUALITY_PARAM_REGEX = Regex("""[?&]q=([^&]+)""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val IN_PARAM_REGEX = Regex("""[?&]in=[^&]*""")

        private val NEWTV_DOMAINS_B64 = listOf(
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy54eXo=",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3RzLmNvbQ==",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3QuYXBw",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmFydA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNj",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNsaWNr",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lmluaw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmxpdmU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnBybw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNob3A=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNpdGU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNwYWNl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnN0b3Jl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnZpcA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lndpa2k=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lnh5eg==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5hcnQ=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5jYw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbmZv",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbms=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5saXZl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5wcm8=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5zdG9yZQ==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy50b3A=",
        )

        private const val THUMBNAILS_PREFIX = "thumbs:"
        private const val EPISODE_PREFIX = "ep:"

        private val sharedPreferences: SharedPreferences by lazy {
            Injekt.get<Application>().getSharedPreferences("cncverse_shared_prefs", 0)
        }

        private val newTvClient: OkHttpClient by lazy {
            Injekt.get<NetworkHelper>().client.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private var cookieValue = ""
        private var cookieTimestamp = 0L
        private var newTvApiBase = ""
        private var newTvUserToken = ""
        private var newTvTokenTimestamp = 0L

        private fun saveBypassCookie(cookie: String) {
            cookieValue = cookie
            cookieTimestamp = System.currentTimeMillis()
            sharedPreferences.edit()
                .putString("nf_cookie", cookie)
                .putLong("nf_cookie_timestamp", cookieTimestamp)
                .apply()
        }

        private fun extractCookieFromHeaders(headers: List<String>): String {
            for (header in headers) {
                if (header.contains("t_hash_t=")) {
                    val value = header.substringAfter("t_hash_t=").substringBefore(";").trim()
                    if (value.isNotEmpty()) return value
                }
            }
            return ""
        }

        /**
         * Primary bypass (matches CNC Verse): posts a synthetic `g-recaptcha-response` UUID to
         * `/verify.php` with `net22.cc` origin/referer and `followRedirects=false` to obtain a
         * 72-hour `t_hash_t` cookie in a single request.
         */
        private fun acquireVerifyPhpCookie(bypassClient: OkHttpClient): String {
            val noRedirectClient = bypassClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            val formBody = FormBody.Builder()
                .add("g-recaptcha-response", UUID.randomUUID().toString())
                .build()

            val verifyUrl = "$BASE_URL/verify.php"
            val request = Request.Builder()
                .url(verifyUrl)
                .post(formBody)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cache-Control", "max-age=0")
                .header("Connection", "keep-alive")
                .header("Origin", "https://net22.cc")
                .header("Referer", "https://net22.cc/verify2")
                .header("sec-ch-ua", "\"Google Chrome\";v=\"147\", \"Not.A/Brand\";v=\"8\", \"Chromium\";v=\"147\"")
                .header("sec-ch-ua-mobile", "?0")
                .header("sec-ch-ua-platform", "\"Windows\"")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-User", "?1")
                .header("Upgrade-Insecure-Requests", "1")
                .header("User-Agent", DEFAULT_USER_AGENT)
                .build()

            return noRedirectClient.newCall(request).execute().use { resp ->
                val fromHeaders = extractCookieFromHeaders(resp.headers.values("Set-Cookie"))
                if (fromHeaders.isNotEmpty()) return@use fromHeaders
                noRedirectClient.cookieJar.loadForRequest(request.url)
                    .firstOrNull { it.name == "t_hash_t" }
                    ?.value
                    .orEmpty()
            }
        }

        /**
         * Fallback bypass (CNC Verse Mobile flow): scrapes `data-addhash`, pings the discovered
         * ad server (`userver.net52.cc`), and polls `/mobile/verify2.php`.
         */
        private fun acquireVerify2Cookie(bypassClient: OkHttpClient): String {
            val homeRequest = Request.Builder()
                .url("$BASE_URL/mobile/home?app=1")
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("X-Requested-With", APP_REQUESTED_WITH)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val homeHtml = bypassClient.newCall(homeRequest).execute().use { it.body.string() }
            val addhash = ADDHASH_REGEX.find(homeHtml)?.groupValues?.get(1).orEmpty()
            if (addhash.isEmpty()) {
                return ""
            }
            val qury = QURY_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "ffr455"
            val vsite = VSITE_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "userver"
            val msiteBase = MSITE_REGEX.find(homeHtml)?.groupValues?.get(1)
                ?.let { raw -> MSITE_VSITE_REGEX.replace(raw, vsite).replace("\"", "").replace("'", "").trim() }
                ?.takeIf { it.startsWith("http") }
                ?: "https://$vsite.net52.cc/"

            try {
                val pingClient = bypassClient.newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                val pingUrl = "$msiteBase?$qury=$addhash&a=y&t=${Math.random()}"
                val pingRequest = Request.Builder()
                    .url(pingUrl)
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .header("X-Requested-With", APP_REQUESTED_WITH)
                    .header("Referer", "$BASE_URL/mobile/home?app=1")
                    .build()
                pingClient.newCall(pingRequest).execute().close()
            } catch (e: Exception) {
            }

            val formBody = FormBody.Builder()
                .addEncoded("verify", addhash)
                .build()

            val pollClient = bypassClient.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()

            for (attempt in 1..6) {
                SystemClock.sleep(if (attempt == 1) 2500L else 3000L)

                val verifyRequest = Request.Builder()
                    .url("$BASE_URL/mobile/verify2.php")
                    .post(formBody)
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Referer", "$BASE_URL/mobile/home?app=1")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .build()

                val (bodyStr, setCookieHeaders) = try {
                    pollClient.newCall(verifyRequest).execute().use { resp ->
                        resp.body.string() to resp.headers.values("Set-Cookie")
                    }
                } catch (e: Exception) {
                    "" to emptyList<String>()
                }

                if (bodyStr.contains("\"statusup\":\"All Done\"") || bodyStr.contains("All Done")) {
                    val cookie = extractCookieFromHeaders(setCookieHeaders).ifEmpty {
                        pollClient.cookieJar.loadForRequest(verifyRequest.url)
                            .firstOrNull { it.name == "t_hash_t" }
                            ?.value
                            .orEmpty()
                    }
                    if (cookie.isNotEmpty()) {
                        return cookie
                    }
                }
            }
            return ""
        }

        @Synchronized
        private fun getBypassCookie(force: Boolean = false): String {
            val now = System.currentTimeMillis()
            val savedCookie = if (force) null else sharedPreferences.getString("nf_cookie", null)
            val savedTimestamp = if (force) 0L else sharedPreferences.getLong("nf_cookie_timestamp", 0L)

            if (!savedCookie.isNullOrEmpty() && (savedCookie.contains("::") || savedCookie.contains("%3A%3A")) && now - savedTimestamp < 43_200_000L) {
                cookieValue = savedCookie
                cookieTimestamp = savedTimestamp
                return savedCookie
            }

            try {
                val network = Injekt.get<NetworkHelper>()
                val bypassClient = network.client.newBuilder()
                    .addInterceptor(CloudflareInterceptor(network.client, DEFAULT_USER_AGENT))
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                val verifyPhpCookie = try {
                    acquireVerifyPhpCookie(bypassClient)
                } catch (e: Exception) {
                    ""
                }
                if (verifyPhpCookie.isNotEmpty()) {
                    saveBypassCookie(verifyPhpCookie)
                    return verifyPhpCookie
                }

                val verify2Cookie = acquireVerify2Cookie(bypassClient)
                if (verify2Cookie.isNotEmpty()) {
                    saveBypassCookie(verify2Cookie)
                    return verify2Cookie
                }
            } catch (e: Exception) {
            }

            return cookieValue
        }

        @Synchronized
        private fun clearBypassCookie() {
            cookieValue = ""
            cookieTimestamp = 0L
            sharedPreferences.edit()
                .remove("nf_cookie")
                .remove("nf_cookie_timestamp")
                .apply()
        }

        @Synchronized
        private fun resolveNewTvApiBase(): String {
            if (newTvApiBase.isNotBlank()) return newTvApiBase
            val now = System.currentTimeMillis()
            val savedBase = sharedPreferences.getString("newtv_api_base", null)
            val savedTs = sharedPreferences.getLong("newtv_api_base_ts", 0L)
            if (!savedBase.isNullOrBlank() && now - savedTs < 43_200_000L) {
                newTvApiBase = savedBase
                return savedBase
            }

            for (domainB64 in NEWTV_DOMAINS_B64) {
                val domain = decodeBase64(domainB64).trimEnd('/')
                if (domain.isEmpty()) continue
                try {
                    val req = Request.Builder()
                        .url("$domain/checknewtv.php")
                        .header("Accept", "application/json, text/plain, */*")
                        .header("Cache-Control", "no-cache, no-store, must-revalidate")
                        .header("Pragma", "no-cache")
                        .header("Expires", "0")
                        .header("User-Agent", NEWTV_PLAYER_USER_AGENT)
                        .header("X-Requested-With", NEWTV_REQUESTED_WITH)
                        .build()
                    newTvClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val tokenHash = JSONObject(resp.body.string()).optString("token_hash")
                        if (tokenHash.isNotBlank()) {
                            val resolved = decodeBase64(tokenHash).trimEnd('/')
                            if (resolved.startsWith("http")) {
                                newTvApiBase = resolved
                                sharedPreferences.edit()
                                    .putString("newtv_api_base", resolved)
                                    .putLong("newtv_api_base_ts", System.currentTimeMillis())
                                    .apply()
                                return resolved
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return NEWTV_DEFAULT_API_BASE
        }

        @Synchronized
        private fun getNewTvUserToken(apiBase: String, forceRefresh: Boolean): String {
            val now = System.currentTimeMillis()
            if (!forceRefresh && newTvUserToken.isNotEmpty() && now - newTvTokenTimestamp < 3_600_000L) {
                return newTvUserToken
            }
            return try {
                val req = Request.Builder()
                    .url("$apiBase/newtv/otp.php")
                    .header("accept", "application/json, text/plain, */*")
                    .header("cache-control", "no-cache, no-store, must-revalidate")
                    .header("expires", "0")
                    .header("otp", "111111")
                    .header("pragma", "no-cache")
                    .header("user-agent", NEWTV_OTP_USER_AGENT)
                    .build()
                newTvClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use ""
                    val token = JSONObject(resp.body.string()).optString("usertoken")
                    if (token.isNotEmpty()) {
                        newTvUserToken = token
                        newTvTokenTimestamp = System.currentTimeMillis()
                    }
                    token
                }
            } catch (e: Exception) {
                ""
            }
        }

        private fun decodeBase64(value: String): String = try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}
