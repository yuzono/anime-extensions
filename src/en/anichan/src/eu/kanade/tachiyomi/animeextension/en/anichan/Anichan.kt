package eu.kanade.tachiyomi.animeextension.en.anichan

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Anichan :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4) { it.host == baseUrl.toHttpUrl().host }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = searchPage(page, "sort" to "POPULARITY_DESC")

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = searchPage(page, "sort" to "START_DATE_DESC", "status" to "RELEASING")

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val params = buildList {
            if (query.isNotBlank()) add("q" to query.trim())
            val sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart()
            when {
                sort != null -> add("sort" to sort)
                query.isBlank() -> add("sort" to "POPULARITY_DESC")
            }
            filters.firstInstanceOrNull<FormatFilter>()?.toUriPart()?.let { add("fmt" to it) }
            filters.firstInstanceOrNull<StatusFilter>()?.toUriPart()?.let { add("status" to it) }
            filters.firstInstanceOrNull<SeasonFilter>()?.toUriPart()?.let { add("season" to it) }
            filters.firstInstanceOrNull<YearFilter>()?.state?.trim()?.let { add("year" to it) }
            filters.firstInstanceOrNull<GenreFilter>()?.included?.takeIf { it.isNotEmpty() }
                ?.let { add("genre" to it.joinToString(",")) }
        }
        return searchPage(page, *params.toTypedArray())
    }

    private suspend fun searchPage(page: Int, vararg params: Pair<String, String>): AnimesPage {
        val url = "$baseUrl/search".toHttpUrl().newBuilder().apply {
            params.filter { it.second.isNotEmpty() }.forEach { addQueryParameter(it.first, it.second) }
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url).asJsoup().apply { fillStreamedParts() }

        val animes = document.select("a.card[href*=/anime/]").mapNotNull { card ->
            val image = card.selectFirst("img")
            val cardTitle = card.selectFirst(".nm")?.text()?.takeIf { it.isNotEmpty() }
                ?: image?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = cardTitle
                thumbnail_url = image?.attr("srcset")?.split(",")?.lastOrNull()?.trim()?.substringBefore(" ")
                    ?.takeIf { it.isNotEmpty() }?.toAbsoluteUrl()
                    ?: image?.absUrl("src")
            }
        }
        val hasNextPage = document.selectFirst("a[href*=page=${page + 1}]") != null
        return AnimesPage(animes, hasNextPage)
    }

    override fun getFilterList() = getFilters()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val document = client.get(getAnimeUrl(anime)).asJsoup()
        val jsonLd = document.select("script[type=application/ld+json]")
            .firstNotNullOfOrNull { script ->
                script.data().takeIf { "\"TVSeries\"" in it || "\"Movie\"" in it }
                    ?.let { runCatching { it.parseAs<JsonLdDto>() }.getOrNull() }
            }

        return SAnime.create().apply {
            url = anime.url
            if (jsonLd != null) {
                title = jsonLd.name?.takeIf { it.isNotBlank() } ?: anime.title
                thumbnail_url = jsonLd.image ?: anime.thumbnail_url
                genre = jsonLd.genre?.joinToString()
                description = buildString {
                    jsonLd.description?.let { append(it.replace(HTML_TAG_REGEX, "").trim(), "\n\n") }
                    jsonLd.numberOfEpisodes?.let { append("Episodes: $it\n") }
                    jsonLd.datePublished?.let { append("Year: $it\n") }
                    jsonLd.aggregateRating?.ratingValue?.content?.let { append("Rating: $it/10\n") }
                }.trim().takeIf { it.isNotEmpty() }
            } else {
                title = document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore("—")?.substringBefore("·")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: anime.title
                thumbnail_url = document.selectFirst("meta[property=og:image]")?.absUrl("content") ?: anime.thumbnail_url
                description = document.selectFirst("meta[name=description]")?.attr("content")
            }
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val anilistId = anime.url.toAnimePath().anilistId
        val dto = client.get("$baseUrl/api/watch/episodes?anilistId=$anilistId").parseAs<EpisodesDto>()
        if (dto.sources.isEmpty()) return emptyList()
        val catalog = client.get("$baseUrl/api/catalog/anime/$anilistId").parseAs<CatalogDto>()
        // `episodes` is the planned total, so cap it at what has aired.
        val aired = catalog.nextAiring?.episode?.minus(1)
        val count = listOfNotNull(dto.episodes, aired).minOrNull() ?: 0
        if (count <= 0) return emptyList()

        val scanlator = if (dto.dubAvailable == true) "Sub & Dub" else "Sub"
        var animePath = anime.url.substringBefore("#").trimEnd('/')
        if (animePath.count { it == '/' } < 3) {
            // `/anime/<id>` redirects to `/anime/<id>/<slug>`, the prefix of the watch pages.
            animePath = client.get(getAnimeUrl(anime)).use { it.request.url.encodedPath }.trimEnd('/')
            require(animePath.startsWith("/anime/$anilistId/")) { "AniChan has no page for ${anime.url}" }
        }
        // Episode titles, air dates and filler marks; the list still loads without them.
        val selfhost = catalog.selfhost?.let { runCatching { it.parseAs<SelfhostDto>() }.getOrNull() }
        val episodeMeta = selfhost?.epMeta.orEmpty()
        val fillers = selfhost?.epFiller.orEmpty()
        return (count downTo 1).map { ep ->
            val meta = episodeMeta[ep.toString()]
            SEpisode.create().apply {
                url = "$animePath/$ep"
                name = meta?.title?.takeIf { it.isNotBlank() }?.let { "Episode $ep: $it" } ?: "Episode $ep"
                episode_number = ep.toFloat()
                date_upload = dateFormat.tryParse(meta?.airDate)
                fillermark = fillers[ep.toString()]?.content == "filler"
                summary = meta?.overview
                preview_url = meta?.image
                this.scanlator = scanlator
            }
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val path = episode.url.toAnimePath()
        val ep = path.episode ?: throw IOException("Missing episode number in ${episode.url}")

        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet())!!
        val excludedTypes = preferences.getStringSet(PREF_EXCLUDE_TYPE_KEY, emptySet())!!
        val categories = listOf("sub", "dub").filter { it.uppercase() !in excludedTypes }
        if (categories.isEmpty()) return emptyList()

        val requests = categories.flatMap { category ->
            // The player loads its servers in two tiers; without one the site answers with an empty list.
            SERVER_TIERS.map { tier ->
                category to "$baseUrl/api/watch/servers?anilistId=${path.anilistId}&ep=$ep&category=$category&tier=$tier"
            }
        }

        val sourcesByServer = linkedMapOf<String, MutableList<ServerSource>>()
        for ((category, servers) in fetchServers(getEpisodeUrl(episode), requests)) {
            val audio = if (category == "dub") "Dub" else "Sub"
            servers.forEach { server ->
                val serverName = (server.label ?: server.name)?.replace("★", "")?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "Server"
                if (serverName in excludedServers) return@forEach
                sourcesByServer.getOrPut(serverName) { mutableListOf() } += ServerSource(
                    audio = audio,
                    type = server.type,
                    stream = server.stream,
                    embed = server.embed,
                    subtitles = server.subtitles,
                    intro = server.intro,
                    outro = server.outro,
                )
            }
        }

        return sourcesByServer.map { (serverName, sources) ->
            Hoster(hosterName = serverName, internalData = sources.toJsonString())
        }
    }

    /**
     * Fetches each (category, url) request through the app's WebView, which holds the watch session,
     * and returns the decrypted servers grouped by category.
     */
    private suspend fun fetchServers(pageUrl: String, requests: List<Pair<String, String>>): Map<String, List<ServerDto>> {
        val cached = cachedSiteKeys
        var keys = cached ?: loadSiteKeys(pageUrl)
        var keysAreFresh = cached == null
        while (true) {
            val session = fetchWithWatchSession(baseUrl, pageUrl, headers["User-Agent"], requests.map { it.second }, mapOf("X-Wk" to keys.keyId))
                ?: throw SessionException()
            if (session.responses.size != requests.size) throw IOException("AniChan's server list didn't load")
            val lists = session.responses.map { it.toServers(keys, session.key) }
            if (lists.all { it != null }) {
                return requests.zip(lists) { (category, _), servers -> category to servers!! }
                    .groupBy({ it.first }, { it.second })
                    .mapValues { (_, tiers) -> tiers.flatten().distinctBy { it.name ?: it.label ?: it.stream ?: it.embed } }
            }
            if (keysAreFresh) throw SessionException()
            // The site may have rotated its keys; reload them once before giving up.
            keys = loadSiteKeys(pageUrl)
            keysAreFresh = true
        }
    }

    /**
     * The servers in this response, or null if it was refused or can't be decrypted with [keys]: both
     * happen with an expired session, and also with keys the site has since rotated.
     */
    private fun WebResponse.toServers(keys: SiteKeys, sessionKey: String): List<ServerDto>? {
        when {
            status == 401 || status == 403 -> return null
            status == 0 -> throw IOException("Couldn't reach AniChan")
            status !in 200..299 -> {
                val detail = runCatching { body.parseAs<ErrorDto>().detail }.getOrNull()
                if (detail == "session") return null
                throw IOException("HTTP error $status")
            }
        }
        val dto = body.parseAs<ServersDto>()
        if (dto.v != 1) return dto.servers
        val plain = runCatching { keys.decrypt(sessionKey, dto.i!!, dto.d!!) }.getOrNull() ?: return null
        return plain.parseAs<ServersDto>().servers
    }

    @Volatile
    private var cachedSiteKeys: SiteKeys? = null

    private suspend fun loadSiteKeys(pageUrl: String): SiteKeys {
        val scripts = client.get(pageUrl, cacheControl = CacheControl.FORCE_NETWORK).asJsoup()
            .select("script[src*=/_next/static/chunks/]")
            .map { it.absUrl("src") }
            .distinct()
            // The player's chunk has so far been webpack chunk 7621; look there first.
            .sortedByDescending { "/7621-" in it }
        for (script in scripts) {
            val keys = SiteKeys.fromScript(client.get(script).body.string()) ?: continue
            cachedSiteKeys = keys
            return keys
        }
        throw IOException("Couldn't find AniChan's player keys")
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(server, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.internalData.parseAs<List<ServerSource>>()
        .parallelCatchingFlatMap { source -> videosFromSource(hoster.hosterName, source) }

    private fun videosFromSource(serverName: String, source: ServerSource): List<Video> = videosWithoutTimestamps(serverName, source)
        .map { video -> video.copy(timestamps = source.timestamps()) }

    private fun ServerSource.timestamps(): List<TimeStamp> = listOfNotNull(
        intro?.toTimeStamp("Opening", ChapterType.Opening),
        outro?.toTimeStamp("Ending", ChapterType.Ending),
    )

    private fun SkipDto.toTimeStamp(name: String, type: ChapterType): TimeStamp? {
        val start = start ?: return null
        val end = end?.takeIf { it > start } ?: return null
        return TimeStamp(start, end, name, type)
    }

    private fun videosWithoutTimestamps(serverName: String, source: ServerSource): List<Video> {
        val subtitles = source.subtitles.mapNotNull { sub ->
            val subUrl = (sub.ass ?: sub.url)?.toAbsoluteUrl() ?: return@mapNotNull null
            Track(subUrl, sub.lang ?: "Subtitle")
        }

        val stream = source.stream?.takeIf { it.isNotBlank() }?.toAbsoluteUrl()
        if (source.type != "embed" && stream != null) {
            val masterHeaders = streamHeaders(stream)
            return playlistUtils.extractFromHls(
                playlistUrl = stream,
                referer = "$baseUrl/",
                masterHeadersGen = { _, _ -> masterHeaders },
                videoHeadersGen = { _, _, videoUrl -> streamHeaders(videoUrl) },
                videoNameGen = { quality -> "$quality [${source.audio}]" },
                subtitleList = subtitles,
            ).ifEmpty {
                listOf(
                    Video(
                        videoUrl = stream,
                        videoTitle = "$serverName [${source.audio}]",
                        headers = masterHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }

        val embed = source.embed?.takeIf { it.isNotBlank() }?.toAbsoluteUrl() ?: return emptyList()
        return universalExtractor.videosFromUrl(embed, headers, prefix = "$serverName [${source.audio}] ")
            .map { video ->
                if (video.subtitleTracks.isEmpty() && subtitles.isNotEmpty()) video.copy(subtitleTracks = subtitles) else video
            }
    }

    /** Streams on the site's own host need the session cookie, which the player doesn't get from the cookie jar. */
    private fun streamHeaders(url: String): Headers {
        val httpUrl = url.toHttpUrl()
        val builder = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
        if (httpUrl.host == baseUrl.toHttpUrl().host) {
            val cookies = client.cookieJar.loadForRequest(httpUrl)
            if (cookies.isNotEmpty()) builder.set("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" })
        }
        return builder.build()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val audio = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(audio, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================== Utilities =============================

    private class AnimePath(val anilistId: String, val episode: String?)

    /** Parses `/anime/<anilistId>/<slug>[/<episode>]`. */
    private fun String.toAnimePath(): AnimePath {
        val segments = (baseUrl + substringBefore("#")).toHttpUrl().pathSegments.filter { it.isNotEmpty() }
        require(segments.getOrNull(0) == "anime" && segments.size >= 2) { "Unexpected AniChan url: $this" }
        return AnimePath(segments[1], segments.getOrNull(3))
    }

    /**
     * The site streams its pages: parts rendered late come as `<template id="P:x">` placeholders, with
     * their content in a hidden `<div id="S:x">` further down that the page's script moves in.
     */
    private fun Document.fillStreamedParts() {
        select("div[hidden][id^=S:]").forEach { part ->
            val placeholder = getElementById("P:" + part.id().removePrefix("S:")) ?: return@forEach
            part.childNodes().toList().forEach { placeholder.before(it) }
            placeholder.remove()
            part.remove()
        }
    }

    private fun String.toAbsoluteUrl() = if (startsWith("/")) baseUrl + this else this

    private class SessionException : IOException("Open AniChan in WebView and play an episode there to pass its check, then retry")

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred audio",
            default = PREF_TYPE_DEFAULT,
            summary = "%s",
            entries = listOf("Sub", "Dub"),
            entryValues = listOf("sub", "dub"),
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Hide servers",
            summary = "Servers left out of the server list",
            entries = SERVERS,
            entryValues = SERVERS,
            default = emptySet(),
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_TYPE_KEY,
            title = "Hide audio types",
            summary = "Audio types left out of the server list",
            entries = listOf("Sub", "Dub"),
            entryValues = listOf("SUB", "DUB"),
            default = emptySet(),
        )
    }

    companion object {
        private val HTML_TAG_REGEX = Regex("<[^>]*>")
        private val SERVER_TIERS = listOf("fast", "rest")
        private val SERVERS = listOf("HD-1", "HD-2", "vidstream", "vidplay", "kaa")

        private const val PREF_TYPE_KEY = "pref_type"
        private const val PREF_TYPE_DEFAULT = "sub"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "HD-1"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val PREF_EXCLUDE_TYPE_KEY = "pref_exclude_type"
    }
}
