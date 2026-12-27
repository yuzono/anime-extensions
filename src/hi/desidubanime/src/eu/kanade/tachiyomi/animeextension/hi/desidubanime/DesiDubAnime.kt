package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.network.get
import keiyoushi.network.head
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

/** Behind Cloudflare, which the app clears in its WebView. */
@Source
abstract class DesiDubAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds) { it.host == siteHost }

    private val siteHost get() = baseUrl.toHttpUrl().host

    // A getter, so a changed base url applies at once
    private val siteHeaders get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = advancedSearch(page, orderBy = "popular")

    override suspend fun getLatestUpdates(page: Int) = advancedSearch(page, orderBy = "updated")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.trim().toHttpUrlOrNull()?.let { return searchByUrl(it) }

        val language = filters.firstInstanceOrNull<LanguageFilter>()?.slug.orEmpty()
        if (language.isNotEmpty()) return languageListing(language, page)

        val sort = filters.firstInstanceOrNull<SortFilter>()
        val checked = filters.filterIsInstance<CheckBoxGroup>().flatMap { group -> group.checked.map { group.param to it } }
        return advancedSearch(page, query.trim(), sort?.orderBy ?: "popular", sort?.order ?: "DESC", checked)
    }

    override fun getFilterList() = getFilters()

    private suspend fun searchByUrl(url: HttpUrl): AnimesPage {
        val segments = url.pathSegments.filter(String::isNotEmpty)
        if (url.host != siteHost || segments.size < 2 || segments[0] !in listOf("anime", "watch")) throw Exception("Unsupported url")
        val (path, document) = seriesPage("/${segments[0]}/${segments[1]}/")
        val anime = document.toAnimeDetails(SAnime.create().apply { this.url = path })
        return AnimesPage(listOf(anime), false)
    }

    // The site's search page posts its form here; any page carries the key it needs
    private suspend fun advancedSearch(
        page: Int,
        query: String = "",
        orderBy: String,
        order: String = "DESC",
        filters: List<Pair<String, String>> = emptyList(),
    ): AnimesPage {
        val fields = listOf("s_keyword" to query, "orderby" to orderBy, "order" to order) + filters +
            listOf("action" to "advanced_search", "page" to page.toString())
        val data = postSearch(fields)
        val animes = Jsoup.parseBodyFragment(data.html, baseUrl).select(CARD_SELECTOR)
            .mapNotNull { it.toSAnime() }
            .distinctBy { it.url }
        return AnimesPage(animes, data.currentPage < data.maxPages)
    }

    @Volatile
    private var searchNonce: String? = null

    private suspend fun postSearch(fields: List<Pair<String, String>>): SearchData {
        var fresh = false
        while (true) {
            val nonce = searchNonce.takeUnless { fresh } ?: fetchSearchNonce().also { searchNonce = it }
            val body = FormBody.Builder().apply {
                fields.forEach { (name, value) -> add(name, value) }
                add("nonce", nonce)
            }.build()
            val response = client.post("$baseUrl/wp-admin/admin-ajax.php".toHttpUrl(), siteHeaders, body, ensureSuccess = false)
            // An expired key is refused with a 403
            if (response.code == 403 && !fresh) {
                response.close()
                fresh = true
                continue
            }
            if (!response.isSuccessful) {
                response.close()
                throw Exception("HTTP error ${response.code}")
            }
            val result = response.parseAs<SearchResponse>()
            val data = result.data
            if (!result.success || data !is JsonObject) {
                throw Exception((data as? JsonPrimitive)?.contentOrNull ?: "Search failed")
            }
            return data.parseAs<SearchData>()
        }
    }

    private suspend fun fetchSearchNonce(): String {
        val html = client.get("$baseUrl/", siteHeaders, CacheControl.FORCE_NETWORK).bodyString()
        return NONCE_REGEX.find(html)?.groupValues?.get(1) ?: throw Exception("Search is unavailable: the site gave no search key")
    }

    // Language tags are plain archive pages; the search form has no language field
    private suspend fun languageListing(slug: String, page: Int): AnimesPage {
        val url = "$baseUrl/tag/$slug/" + if (page > 1) "page/$page/" else ""
        val response = client.get(url, siteHeaders, ensureSuccess = false)
        // Past the last page the site answers 404
        if (response.code == 404) {
            response.close()
            return AnimesPage(emptyList(), false)
        }
        if (!response.isSuccessful) {
            response.close()
            throw Exception("HTTP error ${response.code}")
        }
        val document = response.useAsJsoup()
        val animes = document.select(CARD_SELECTOR).mapNotNull { it.toSAnime() }.distinctBy { it.url }
        val hasNextPage = document.selectFirst("a[href*=/page/${page + 1}/]") != null
        return AnimesPage(animes, hasNextPage)
    }

    // Cards link to the newest episode; their info button names the series
    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst("a[title][href]") ?: return null
        val seriesUrl = select("button[onclick*=/anime/]").firstNotNullOfOrNull { ANIME_URL_REGEX.find(it.attr("onclick"))?.value }
        val image = selectFirst("img")
        return SAnime.create().apply {
            setUrlWithoutDomain(seriesUrl ?: link.absUrl("href"))
            title = link.attr("title").ifEmpty { image?.attr("alt")?.removeSuffix(" poster").orEmpty() }
                .ifEmpty { return null }
            thumbnail_url = image?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }?.ifEmpty { null }
        }
    }

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = seriesPage(anime.url).second
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(document) else episodes,
        )
    }

    /** The series page and its path. An episode page (from a pasted link) names its series. */
    private suspend fun seriesPage(path: String): Pair<String, Document> {
        val document = client.get(baseUrl + path, siteHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
        if (!path.startsWith("/watch/")) return path to document
        val seriesUrl = (
            document.selectFirst("div.anime-data h4 a[href*=/anime/]")
                ?: document.selectFirst("a[href*=/anime/][title]")
            )?.absUrl("href")?.toHttpUrlOrNull()
            ?: throw Exception("This episode names no series")
        return seriesUrl.encodedPath to client.get(seriesUrl, siteHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
    }

    private fun Document.toAnimeDetails(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        // The heading holds the English and the site's own title; the latter is the one the cards use
        title = select("h1 > span").lastOrNull()?.text()?.ifEmpty { null }
            ?: selectFirst("h1")?.text()?.ifEmpty { null }
            ?: anime.title
        thumbnail_url = selectFirst("img.shadow-lg[data-src]")?.absUrl("data-src")?.ifEmpty { null } ?: anime.thumbnail_url

        val info = select("dl > div").associate { it.selectFirst("dt")?.text().orEmpty() to it.selectFirst("dd") }
        fun field(key: String) = info[key]?.text()?.takeUnless { it.isEmpty() || it == "N/A" }

        genre = info["Genres"]?.select("a")?.joinToString { it.text() }?.ifEmpty { null } ?: field("Genres")
        author = field("Studios")
        description = buildString {
            selectFirst("section[aria-label*=Overview]")?.select("p")
                ?.map { it.text() }?.filter(String::isNotEmpty)
                ?.joinToString("\n\n")
                ?.let(::append)
            val extra = DETAIL_FIELDS.mapNotNull { (key, label) -> field(key)?.let { "$label: $it" } }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    // Seasons are separate entries: the page's other season buttons belong to them
    private suspend fun fetchEpisodes(document: Document): List<SEpisode> {
        val seasonId = document.selectFirst("#seasonContent[data-season]")?.attr("data-season")?.ifEmpty { null }
            ?: document.selectFirst("[id^=watchlist-]")?.id()?.removePrefix("watchlist-")?.ifEmpty { null }
            ?: return emptyList()
        val first = episodePage(seasonId, 1)
        val rest = (2..first.maxPages.coerceAtMost(MAX_EPISODE_PAGES)).toList()
            .parallelMap { episodePage(seasonId, it).episodes }
            .flatten()
        return (first.episodes + rest).map { it.toSEpisode() }.distinctBy { it.url }
    }

    private suspend fun episodePage(seasonId: String, page: Int): EpisodesData {
        val url = "$baseUrl/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "get_episodes")
            .addQueryParameter("anime_id", seasonId)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("order", "desc")
            .build()
        return client.get(url, siteHeaders, CacheControl.FORCE_NETWORK).parseAs<EpisodesResponse>().data ?: EpisodesData()
    }

    // ============================ Video Links =============================

    private class SiteServer(val name: String, val url: HttpUrl, val audio: String)

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, siteHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
        // Each server is "name:url", both base64-encoded; some urls are whole iframe tags
        val servers = document.select("div.player-selection span[data-embed-id]").mapNotNull { span ->
            val (name, embed) = span.attr("data-embed-id").split(':', limit = 2).takeIf { it.size == 2 }
                ?.map { runCatching { String(Base64.decode(it, Base64.DEFAULT)) }.getOrNull() ?: return@mapNotNull null }
                ?: return@mapNotNull null
            val url = (IFRAME_SRC_REGEX.find(embed)?.groupValues?.get(1) ?: embed).trim().toHttpUrlOrNull()
                ?: return@mapNotNull null
            val audio = if (span.closest(".player-sub") != null) "Sub" else "Dub"
            SiteServer(span.text().ifEmpty { name }, url, audio)
        }

        val hosters = servers.parallelCatchingFlatMap { server ->
            when (val type = serverType(server.name, server.url.host)) {
                null -> emptyList()
                ServerType.MIRROR -> mirrorHosters(server)
                else -> listOf(hoster(type, "${server.name} (${server.audio})", server.url))
            }
        }.distinctBy { it.hosterUrl }

        if (hosters.isEmpty() && servers.isNotEmpty()) {
            throw Exception("No supported server among: ${servers.joinToString { it.name }}")
        }
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
        return hosters.sortedByDescending { it.internalData == preferred }
    }

    private fun hoster(type: ServerType, name: String, url: HttpUrl) = Hoster(hosterUrl = url.toString(), hosterName = name, internalData = type.name)

    // The "Mirror" player lists the same file on several hosts
    private suspend fun mirrorHosters(server: SiteServer): List<Hoster> {
        val sid = server.url.pathSegments.lastOrNull(String::isNotEmpty) ?: return emptyList()
        // Its embed redirects to the player's current host, which serves the list
        val playerUrl = client.head(server.url, headers, ensureSuccess = false).use { it.request.url }
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        val body = FormBody.Builder()
            .add("sid", sid)
            .add("UserFavSite", "")
            .add("currentDomain", "[\"$siteHost\",\"${playerUrl.host}\"]")
            .build()
        val mirrorHeaders = headers.newBuilder()
            .set("Referer", playerUrl.toString())
            .set("Origin", origin)
            .build()
        val result = client.post("$origin/embedhelper2.php".toHttpUrl(), mirrorHeaders, body).parseAs<MirrorResponse>()
        val files = when (val files = result.mresult) {
            is JsonObject -> files.mapValues { it.value.jsonPrimitive.contentOrNull }
            is JsonPrimitive -> files.contentOrNull?.let { String(Base64.decode(it, Base64.DEFAULT)).parseAs<Map<String, String?>>() }
            else -> null
        }.orEmpty()
        return files.mapNotNull { (key, id) ->
            val source = result.sources[key] ?: return@mapNotNull null
            val url = (source.siteUrl.orEmpty() + id.orEmpty().ifEmpty { return@mapNotNull null } + source.embedSuffix.orEmpty())
                .toHttpUrlOrNull() ?: return@mapNotNull null
            val type = serverType(source.friendlyName ?: key, url.host)?.takeIf { it != ServerType.MIRROR } ?: return@mapNotNull null
            hoster(type, "${server.name} - ${type.label} (${server.audio})", url)
        }
    }

    // Most extractors block on network calls
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val videos = when (val type = ServerType.valueOf(hoster.internalData)) {
            ServerType.ABYSS -> AbyssExtractor(client, headers).videosFromUrl(url, "Abyss - ")
            ServerType.VIDMOLY -> VidMolyExtractor(client, siteHeaders).videosFromUrl(url)
            ServerType.VIDARA -> VidaraExtractor(client, headers).videosFromUrl(url)
            ServerType.BYSE -> FilemoonExtractor(client).videosFromUrl(byseEmbedUrl(url), "Byse - ", headers, "$baseUrl/")
            ServerType.STREAMRUBY -> streamRubyVideos(url)
            ServerType.STREAMHG -> StreamWishExtractor(client, headers).videosFromUrl(url) { "${type.label} - $it" }
            ServerType.EARNVIDS -> VidHideExtractor(client, headers).videosFromUrl(url) { "${type.label} - $it" }
            ServerType.DOOD -> DoodExtractor(client).videosFromUrl(url)
            ServerType.STREAMTAPE -> StreamTapeExtractor(client).videosFromUrl(url)
            ServerType.MIRROR -> emptyList()
        }
        videos.sortVideos()
    }

    // StreamRuby's embed page names its playlist, which carries every dubbed audio track.
    // lib:streamwishextractor drops absolute embed urls (embed-<id>.html); use it once it takes them.
    private suspend fun streamRubyVideos(url: String): List<Video> {
        val script = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
            .selectFirst("script:containsData(m3u8)")?.data()
            ?: return emptyList()
        val player = if ("eval(function(p,a,c" in script) JsUnpacker.unpackAndCombine(script) ?: script else script
        val playlistUrl = M3U8_REGEX.find(player)?.value ?: return emptyList()
        return PlaylistUtils(client, headers).extractFromHls(
            playlistUrl,
            referer = "https://${url.toHttpUrl().host}/",
            videoNameGen = { "${ServerType.STREAMRUBY.label} - $it" },
        )
    }

    // Byse download links (/d/<id>) play from their embed page (/e/<id>)
    private fun byseEmbedUrl(url: String): String {
        val httpUrl = url.toHttpUrl()
        if (httpUrl.pathSegments.firstOrNull() != "d") return url
        return httpUrl.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = PLAYABLE_SERVERS.map { it.label },
            entryValues = PLAYABLE_SERVERS.map { it.name },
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
        private const val CARD_SELECTOR = "article.anime-card"
        private const val MAX_EPISODE_PAGES = 100

        private val NONCE_REGEX = Regex(""""search_actions"\s*:\s*"(\w+)"""")
        private val ANIME_URL_REGEX = Regex("""https?://[^/'"\s]+/anime/[^/'"\s]+/""")
        private val IFRAME_SRC_REGEX = Regex("""src=["']?(https?://[^"'\s>]+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val M3U8_REGEX = Regex("""https?://[^"']+\.m3u8[^"']*""")

        private val DETAIL_FIELDS = listOf(
            "English" to "English",
            "Native" to "Native",
            "Synonyms" to "Synonyms",
            "Type" to "Type",
            "Episodes" to "Episodes",
            "Aired" to "Aired",
            "Tags" to "Languages",
        )

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = ServerType.BYSE.name
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val PLAYABLE_SERVERS = ServerType.entries.filter { it != ServerType.MIRROR }
    }
}

private enum class ServerType(val label: String) {
    ABYSS("Abyss"),
    BYSE("Byse"),
    DOOD("DoodStream"),
    EARNVIDS("EarnVids"),
    MIRROR("Mirror"),
    STREAMHG("StreamHG"),
    STREAMRUBY("StreamRuby"),
    STREAMTAPE("Streamtape"),
    VIDARA("Vidara"),
    VIDMOLY("VidMoly"),
}

/** By the server's name (the site's label, or a mirror's host key) and its host; null when unsupported. */
private fun serverType(name: String, host: String): ServerType? {
    val key = name.lowercase()
    return when {
        "filesforever" in host || key.startsWith("mirror") -> ServerType.MIRROR
        AbyssExtractor.isAbyssHost(host) || "abyss" in key -> ServerType.ABYSS
        "vidmoly" in host -> ServerType.VIDMOLY
        "vidara" in host || "vidara" in key -> ServerType.VIDARA
        "byse" in host || "filemoon" in host || "byse" in key || "filemoon" in key -> ServerType.BYSE
        "streamruby" in host || "rubystm" in host || "nuvorel" in host || "ruby" in key -> ServerType.STREAMRUBY
        "streamhg" in key -> ServerType.STREAMHG
        "morencius" in host || "earnvids" in key || "evids" in key || "vidhide" in key -> ServerType.EARNVIDS
        "dood" in host || "playmogo" in host || "dood" in key -> ServerType.DOOD
        "streamtape" in host || "streamtape" in key -> ServerType.STREAMTAPE
        else -> null
    }
}
