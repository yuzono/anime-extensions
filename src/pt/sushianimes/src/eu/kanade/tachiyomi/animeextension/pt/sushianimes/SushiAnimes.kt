package eu.kanade.tachiyomi.animeextension.pt.sushianimes

import android.util.Log
import androidx.preference.PreferenceScreen
import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

@Source
abstract class SushiAnimes :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.newCall(GET("$baseUrl/trends", headers)).awaitSuccess().useAsJsoup()
        val anime = document.select("a.list-trend:not(:has(.hentai-list-media))").map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.selectFirst(".list-title")!!.text()
                thumbnail_url = element.selectFirst(".media-cover")?.attr("data-src")
                description = element.selectFirst(".list-description")?.text()
            }
        }
        return AnimesPage(anime, false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.newCall(GET("$baseUrl/episodios?page=$page", headers)).awaitSuccess().useAsJsoup()
        val anime = document.select(".episode-grid a.list-movie:not(:has(.hentai-list-media))").map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.selectFirst(".list-caption")!!.text()
                thumbnail_url = element.selectFirst(".media-episode")?.attr("data-src")
            }
        }
        val hasNextPage = document.selectFirst("a.btn.btn-theme.ml-2") != null
        return AnimesPage(anime, hasNextPage)
    }

    // =============================== Search ===============================
    override fun getFilterList(): AnimeFilterList = SushiAnimesFilters.getFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage = when {
        query.startsWith("https://") -> handleUrlSearch(page, query, filters)
        query.startsWith(PREFIX_SEARCH) -> handlePathSearch(query)
        query.isBlank() -> browseCatalog(page, filters)
        else -> searchAnime(query)
    }

    private suspend fun browseCatalog(page: Int, filters: AnimeFilterList): AnimesPage {
        val path = SushiAnimesFilters.catalogPath(filters)
        val url = "$baseUrl$path".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .apply {
                SushiAnimesFilters.toJson(filters)?.let { addQueryParameter("filter", it) }
            }
            .build()
        val request = GET(url, headers)
        val document = passAdultGateIfNeeded(request, client.newCall(request).awaitSuccess().useAsJsoup())
        val anime = document.select("div.list-movie").map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
                title = element.selectFirst(".list-title")!!.text()
                thumbnail_url = element.selectFirst(".media-cover")?.attr("data-src")
            }
        }
        val hasNextPage = document.selectFirst("a.page-link[href*=\"page=${page + 1}\"]") != null
        return AnimesPage(anime, hasNextPage)
    }

    private suspend fun handleUrlSearch(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val url = query.toHttpUrl()
        if (url.host != baseUrl.toHttpUrl().host) {
            throw IllegalArgumentException("Unsupported URL host: ${url.host}")
        }
        val searchQuery = if (url.pathSegments.size > 1) {
            "${url.pathSegments[0]}/${url.pathSegments[1]}"
        } else {
            url.pathSegments.getOrNull(0)?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Unsupported URL path: ${url.pathSegments}")
        }
        return getSearchAnime(page, "${PREFIX_SEARCH}$searchQuery", filters)
    }

    private suspend fun handlePathSearch(query: String): AnimesPage {
        val path = query.removePrefix(PREFIX_SEARCH)
        val request = GET("$baseUrl/$path", headers)
        val response = client.newCall(request).awaitSuccess()
        val document = passAdultGateIfNeeded(response.request, response.useAsJsoup())
        val doc = resolveRealDoc(document)
        val details = parseAnimeDetails(doc).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    private suspend fun searchAnime(query: String): AnimesPage {
        val url = "$baseUrl/search".toHttpUrl().newBuilder()
            .addPathSegment(query)
            .build()
        val document = client.newCall(GET(url, headers = headers)).awaitSuccess().useAsJsoup()
        val anime = document.select("div.list-movie").map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
                title = element.selectFirst(".list-title")!!.text()
                thumbnail_url = element.selectFirst(".media-cover")?.attr("data-src")
            }
        }
        return AnimesPage(anime, false)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val request = GET("$baseUrl${anime.url}", headers)
        val document = passAdultGateIfNeeded(request, client.newCall(request).awaitSuccess().useAsJsoup())
        val doc = resolveRealDoc(document)

        val details = if (fetchDetails) parseAnimeDetails(doc).apply { url = anime.url } else anime
        val episodeList = if (fetchEpisodes) parseEpisodeList(doc) else episodes
        return SAnimeUpdate(details, episodeList)
    }

    private fun parseAnimeDetails(doc: Document): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(doc.location())
        title = doc.selectFirst("#title")?.text()
            ?: throw IllegalStateException("Title element not found in anime details")
        thumbnail_url = doc.selectFirst(".media-cover img")?.attr("src")
        description =
            doc.selectFirst(".detail-attr:contains(Sinopse) .text,.detail-attr:contains(Descrição) .text")
                ?.text()
        genre = doc.select(".category-list a, .categories a").eachText().joinToString()
        status = parseStatus(doc.selectFirst("#airing, #completed, .anime_status span")?.text())
    }

    private fun parseStatus(raw: String?): Int = when {
        raw.isNullOrBlank() -> SAnime.UNKNOWN
        raw.contains("progresso", ignoreCase = true) ||
            raw.contains("andamento", ignoreCase = true) -> SAnime.ONGOING
        raw.contains("completo", ignoreCase = true) ||
            raw.contains("finalizado", ignoreCase = true) ||
            raw.contains("conclu", ignoreCase = true) -> SAnime.COMPLETED
        raw.contains("hiato", ignoreCase = true) ||
            raw.contains("pausa", ignoreCase = true) -> SAnime.ON_HIATUS
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    private fun parseEpisodeList(doc: Document): List<SEpisode> {
        val script = doc.selectFirst("script[type=\"application/ld+json\"]")
            ?: return emptyList()

        // Movies expose a single "Assistir" button instead of a season list.
        doc.selectFirst("a.btn:contains(Assistir)")?.let { btnMovie ->
            return parseMovieEpisode(btnMovie)
        }

        return parseSeriesEpisodes(script.data().trim().let(::sanitizeLdJsonNames))
    }

    private fun parseMovieEpisode(btnMovie: Element): List<SEpisode> = listOf(
        SEpisode.create().apply {
            setUrlWithoutDomain(btnMovie.absUrl("href"))
            name = "Filme"
            episode_number = 1F
        },
    )

    private fun parseSeriesEpisodes(jsonString: String): List<SEpisode> {
        val anime = try {
            jsonString.parseAs<AnimeDto>(JSON)
        } catch (e: Exception) {
            Log.w("SushiAnimes", "Failed to parse LD+JSON: ${e.message}")
            return emptyList()
        }

        val episodes = anime.containsSeason.flatMap { season ->
            season.episode.map { episode ->
                SEpisode.create().apply {
                    setUrlWithoutDomain(episode.url)
                    name =
                        "Temporada ${season.seasonNumber} x ${episode.episodeNumber} - ${episode.name}"
                    episode_number = episode.episodeNumber.toFloatOrNull() ?: 0F
                }
            }
        }
        // Reverse so the list reads newest-first (site exposes oldest-first).
        return episodes.reversed()
    }

    // ============================ Video Links =============================
    private val bloggerExtractor by lazy { BloggerExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val request = GET("$baseUrl${episode.url}", headers)
        val document = passAdultGateIfNeeded(request, client.newCall(request).awaitSuccess().useAsJsoup())

        val embeds = document.select("[data-embed]").distinctBy { it.attr("data-embed") }
        if (embeds.isEmpty()) return emptyList()

        val episodeUrl = "$baseUrl${episode.url}"
        val csrfToken = extractCsrfToken(document)
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
        val hosters = embeds.map { embed ->
            val id = embed.attr("data-embed")
            val playerName = embed.attr("data-player-name").ifBlank { "Player $id" }
            Hoster(
                hosterUrl = episodeUrl,
                hosterName = playerName,
                internalData = "$id|$csrfToken",
            )
        }
        if (preferredQuality == PREF_QUALITY_DEFAULT) return hosters

        return hosters.sortedByDescending { hoster ->
            !hoster.hosterName.startsWith("Player ") &&
                qualityFromLabel(hoster.hosterName) == preferredQuality
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        hoster.videoList?.let { return it }

        val parts = hoster.internalData.split("|", limit = 2)
        val id = parts.getOrNull(0)?.takeIf(String::isNotBlank) ?: return emptyList()
        val csrfToken = parts.getOrNull(1).orEmpty()
        val playerName = hoster.hosterName.takeUnless { it.startsWith("Player ") }.orEmpty()

        val requestHeaders = headers.newBuilder()
            .set("Referer", hoster.hosterUrl.ifBlank { "$baseUrl/" })
            .apply { if (csrfToken.isNotBlank()) add("X-CSRF-TOKEN", csrfToken) }
            .build()

        val formBody = FormBody.Builder()
            .add("id", id)
            .apply { if (csrfToken.isNotBlank()) add("_TOKEN", csrfToken) }
            .build()

        val response = client.newCall(POST("$baseUrl/ajax/embed", requestHeaders, formBody)).awaitSuccess()
        return parseEmbedVideos(response.bodyString(), playerName)
    }

    /**
     * Parses the HTML returned by /ajax/embed. It can be:
     *  - one or more <iframe src="..."> (e.g. the proxy.php?src=<real url> wrapper);
     *  - a script-based response exposing `var playerEmbed = "<url>"` and
     *    `var playerName = "<label>"` (e.g. "FullHD / HLS").
     */
    private suspend fun parseEmbedVideos(body: String, fallbackName: String = ""): List<Video> {
        val doc = Jsoup.parse(body, baseUrl)

        val srcdocIframe = doc.selectFirst("iframe[srcdoc]")
        if (srcdocIframe != null) {
            val title = srcdocIframe.attr("title").ifBlank { fallbackName }
            val srcdocBody = srcdocIframe.attr("srcdoc")
            val srcdocDoc = Jsoup.parse(srcdocBody, baseUrl)
            val nestedIframes = srcdocDoc.select("iframe[src]")
            val srcdocVideos = nestedIframes.flatMap { iframe ->
                runCatching { parseIframeVideos(Elements(iframe)) }.getOrDefault(emptyList())
            }.ifEmpty {
                parseScriptVideos(srcdocBody, title)
            }
            if (srcdocVideos.isNotEmpty()) return srcdocVideos
        }

        val srcIframes = doc.select("iframe[src]")
        if (srcIframes.isNotEmpty()) {
            return parseIframeVideos(srcIframes)
        }

        return parseScriptVideos(body, fallbackName)
    }

    private suspend fun parseIframeVideos(iframes: Elements): List<Video> {
        val videos = mutableListOf<Video>()
        for (iframe in iframes) {
            val rawSrc = iframe.attr("abs:src").ifBlank { iframe.attr("src") }
            val videoUrl = if (rawSrc.contains("proxy.php") || rawSrc.contains("/api/watch")) {
                // The proxy/watch wrapper carries the real player URL in ?src=<real url>.
                rawSrc.toHttpUrlOrNull()?.queryParameter("src") ?: rawSrc
            } else {
                rawSrc
            }
            // Guard against relative/malformed URLs that would crash downstream extractors.
            if (videoUrl.toHttpUrlOrNull() == null) continue
            videos.addAll(getVideosFromUrl(videoUrl))
        }
        return videos
    }

    private fun parseScriptVideos(body: String, fallbackName: String = ""): List<Video> {
        val rawUrl = PLAYER_EMBED_REGEX.find(body)?.groupValues?.get(1) ?: return emptyList()
        val directUrl = rawUrl.replace("\\/", "/")

        val quality = (
            PLAYER_NAME_REGEX.find(body)?.groupValues?.get(1)?.takeIf(String::isNotBlank)
                ?: fallbackName
            )
            .takeIf(String::isNotBlank)
            ?.let(::qualityFromLabel)
            .orEmpty()

        val label = if (quality.isBlank()) "Sushi Animes" else "Sushi Animes - $quality"

        return listOf(Video(videoUrl = directUrl, videoTitle = label, headers = headers))
    }

    /**
     * Maps a player label (e.g. "FHD", "fullhd", "FullHD / HLS", "1080") to a quality tag.
     */
    private fun qualityFromLabel(label: String): String {
        val l = label.lowercase()
        return when {
            "fullhd" in l || "fhd" in l || "1080" in l -> "1080p"
            "720" in l || ("hd" in l && "fullhd" !in l) -> "720p"
            "480" in l || "sd" in l -> "480p"
            "360" in l -> "360p"
            "240" in l -> "240p"
            else -> label
        }
    }

    /**
     * Decides how to extract videos based on the player URL.
     */
    private suspend fun getVideosFromUrl(url: String): List<Video> {
        val httpUrl = url.toHttpUrlOrNull() ?: return emptyList()
        val isHttpsOrHttp = httpUrl.scheme == "https" || httpUrl.scheme == "http"
        val isBloggerHost = httpUrl.host == "blogger.com" || httpUrl.host == "www.blogger.com"

        return when {
            isHttpsOrHttp && isBloggerHost -> bloggerExtractor.videosFromUrl(httpUrl.toString(), headers)
            else -> emptyList()
        }
    }

    /**
     * Extracts the CSRF token the site expects on POST requests, trying in order:
     *  - `<meta name="csrf-token" content="...">`;
     *  - `var _TOKEN = "..."` inside an inline script.
     * Returns an empty string when no token is found (the request may still succeed).
     */
    private fun extractCsrfToken(document: Document): String {
        val fromMeta = document.selectFirst("meta[name=\"csrf-token\"]")?.attr("content")
        if (!fromMeta.isNullOrBlank()) return fromMeta

        val fromScript = document.selectFirst("script:containsData(_TOKEN)")?.data()
            ?.let { CSRF_TOKEN_REGEX.find(it)?.groupValues?.get(1) }
        if (!fromScript.isNullOrBlank()) return fromScript

        Log.w("SushiAnimes", "CSRF token not found on page")
        return ""
    }

    // ============================= Utilities ==============================
    private suspend fun passAdultGateIfNeeded(request: Request, document: Document): Document {
        if (document.selectFirst("#adultGate") == null) return document

        val csrfToken = extractCsrfToken(document)

        val formBody = FormBody.Builder()
            .add("mode", "guest_adult")
            .apply { if (csrfToken.isNotBlank()) add("_TOKEN", csrfToken) }
            .build()

        val verifyHeaders = headers.newBuilder()
            .set("Referer", request.url.toString())
            .apply { if (csrfToken.isNotBlank()) add("X-CSRF-TOKEN", csrfToken) }
            .build()

        client.newCall(POST("$baseUrl/ajax/ageverify", verifyHeaders, formBody))
            .awaitSuccess()
            .close()

        val retriedDoc = client.newCall(request).awaitSuccess().useAsJsoup()
        if (retriedDoc.selectFirst("#adultGate") != null) {
            throw Exception("Failed to bypass adult age verification gate")
        }
        return retriedDoc
    }

    private suspend fun resolveRealDoc(document: Document): Document {
        val menu = document.selectFirst(".episode-nav .home-list a")
        if (menu != null) {
            val originalUrl = menu.attr("href")
            return try {
                client.newCall(GET(originalUrl, headers)).awaitSuccess().useAsJsoup()
            } catch (e: Exception) {
                Log.w("SushiAnimes", "Failed to resolve real doc from $originalUrl: ${e.message}")
                document
            }
        }

        return document
    }

    /**
     * Uses regex to find the value of `"name": "..."` and escape only the
     * unescaped inner quotes within that value.
     */
    private fun sanitizeLdJsonNames(input: String): String = NAME_VALUE_REGEX.replace(input) { match ->
        val value = match.groupValues[1]
        val escaped = value.replace(UNESCAPED_QUOTE_REGEX, "\\\\\"")
        "\"name\": \"$escaped\""
    }

    // =========================== Preferences =============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Qualidade de vídeo preferida",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        if (quality == PREF_QUALITY_DEFAULT) return this
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    companion object {
        const val PREFIX_SEARCH = "path:"

        val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "Automático"
        private val QUALITY_LIST = listOf("Automático", "1080p", "720p", "360p")

        private val QUALITY_REGEX = Regex("(\\d+)p")

        private val PLAYER_EMBED_REGEX = Regex("""var playerEmbed\s*=\s*["']([^"']+)["']""")
        private val PLAYER_NAME_REGEX = Regex("""var playerName\s*=\s*["']([^"']+)["']""")
        private val CSRF_TOKEN_REGEX = Regex("""_TOKEN\s*=\s*["']([^"']+)["']""")

        private val NAME_VALUE_REGEX = Regex("\"name\"\\s*:\\s*\"(.*?)\",")
        private val UNESCAPED_QUOTE_REGEX = Regex("(?<!\\\\)\"")
    }
}
