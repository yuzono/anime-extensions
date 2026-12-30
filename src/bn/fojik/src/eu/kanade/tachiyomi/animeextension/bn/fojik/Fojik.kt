package eu.kanade.tachiyomi.animeextension.bn.fojik

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class Fojik :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val pageHeaders: Headers
        get() = super.headersBuilder()
            .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            .build()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage(pagedUrl("$baseUrl/movie/", page))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = pagedUrl("$baseUrl/", page).toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
            return fetchAnimesPage(url.toString())
        }
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.selectedValue.orEmpty()
        if (genre.isNotEmpty()) {
            return fetchAnimesPage(pagedUrl("$baseUrl/genre/$genre/", page))
        }
        return getPopularAnime(page)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Genre is ignored on text search"),
        GenreFilter(),
    )

    private fun pagedUrl(path: String, page: Int) = if (page == 1) path else "${path}page/$page/"

    private suspend fun fetchAnimesPage(url: String): AnimesPage {
        val document = client.get(url).asJsoup()
        val animes = document.select(ANIME_SELECTOR).mapNotNull { element ->
            val link = element.selectFirst("div.title a, h3 a") ?: element.selectFirst("a[href]") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text().ifEmpty { element.selectFirst("img")?.attr("alt").orEmpty() }
                thumbnail_url = element.selectFirst("img")?.absUrl("src")?.replace(THUMBNAIL_SIZE_REGEX, "")
            }.takeIf { it.title.isNotEmpty() }
        }
        return AnimesPage(animes, hasNextPage(document))
    }

    private fun hasNextPage(document: Document): Boolean {
        val pageText = document.selectFirst("div.pagination span")?.text().orEmpty()
        PAGINATION_REGEX.find(pageText)?.let { match ->
            val (current, total) = match.destructured
            return current.toInt() < total.toInt()
        }
        return document.selectFirst("div.resppages a span.icon-chevron-right, div.pagination a.next, div.pagination a:contains(Next)") != null
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("div.data h1")?.text() ?: anime.title
        thumbnail_url = document.selectFirst("div.poster img")?.absUrl("src")?.replace(THUMBNAIL_SIZE_REGEX, "") ?: anime.thumbnail_url
        genre = document.select("div.sgeneros a").joinToString { it.text() }
        author = document.select("div.person[itemprop=director] div.name a").joinToString { it.text() }
        artist = document.select("div.person[itemprop=actor] div.name a").joinToString { it.text() }
        val score = document.selectFirst("b#repimdb strong")?.text()?.toDoubleOrNull()
        val synopsis = document.select("div[itemprop=description] > p").map { it.text() }.filter { it.isNotEmpty() }
        description = buildDescription(synopsis.joinToString("\n\n"), score)
    }

    private fun buildDescription(raw: String, score: Double?): String {
        val scoreText = formatScore(score) ?: return raw
        return when (preferences.getString(PREF_SCORE_POSITION_KEY, PREF_SCORE_POSITION_DEFAULT)) {
            "top" -> "$scoreText\n\n$raw".trim()
            "bottom" -> "$raw\n\n$scoreText".trim()
            else -> raw
        }
    }

    private fun formatScore(score: Double?): String? {
        if (score == null || score <= 0.0) return null
        val full = (score / 2).toInt().coerceIn(0, 5)
        return "★".repeat(full) + "☆".repeat(5 - full) + " " + "%.2f".format(Locale.ROOT, score)
    }

    // ============================== Episodes ==============================

    // The links page gets a new url on every visit, so episodes keep the title's url and
    // name their season or episode in the fragment.
    private suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val index = fetchIndexPage(document) ?: return emptyList()
        val links = parseIndexLinks(index)
        if (links.isEmpty()) return emptyList()
        val keyed = links.filter { it.key != null }.distinctBy { it.key!!.lowercase() }
        if (keyed.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }
        return keyed.mapIndexed { idx, link ->
            SEpisode.create().apply {
                val key = link.key!!
                val episodeUrl = (baseUrl + anime.url).toHttpUrl().newBuilder().fragment(key).build()
                url = "${episodeUrl.encodedPath}#${episodeUrl.encodedFragment}"
                name = key
                episode_number = NUMBER_REGEX.find(link.episode ?: link.season!!)?.value?.toFloatOrNull() ?: (idx + 1).toFloat()
            }
        }.reversed()
    }

    // ============================ Hosters/Videos ==========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        val key = url.fragment
        val page = client.get(url.newBuilder().fragment(null).build()).asJsoup()
        val index = fetchIndexPage(page) ?: return emptyList()
        val allLinks = parseIndexLinks(index)
        val links = if (key == null) {
            allLinks.filter { it.key == null }.ifEmpty { allLinks.filterNot { it.isPack } }
        } else {
            allLinks.filter { it.key.equals(key, ignoreCase = true) }
                // Episodes listed before keys named their season were keyed by their last heading only.
                .ifEmpty { allLinks.filter { (it.episode ?: it.season).equals(key, ignoreCase = true) } }
        }

        if (key != null && links.any { it.isPack }) return packHosters(links)

        // Anikku only starts, or falls back to, a video that is not resolved yet when it is marked preferred.
        return links.groupBy { it.server }.map { (server, serverLinks) ->
            Hoster(
                hosterName = server,
                videoList = serverLinks.map { link ->
                    Video(
                        videoTitle = "$server - ${link.label}",
                        resolution = link.resolution,
                        preferred = true,
                        internalData = link.href,
                        initialized = false,
                    )
                },
            )
        }
    }

    /** Season packs are resolved here, as only their link tells whether they are a playable file, an album or an archive. */
    private suspend fun packHosters(links: List<IndexLink>): List<Hoster> {
        val results = coroutineScope {
            links.map { link ->
                async {
                    try {
                        Hoster(hosterName = "${link.server} - ${link.label}", videoList = packVideos(link))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e
                    }
                }
            }.awaitAll()
        }
        val hosters = results.filterIsInstance<Hoster>().filter { !it.videoList.isNullOrEmpty() }
        if (hosters.isEmpty() && results.any { it is ArchiveException }) {
            throw Exception("Only .zip season packs are available here, which can't be played")
        }
        return hosters
    }

    private suspend fun packVideos(link: IndexLink): List<Video> {
        val fileUrl = resolveGo2Link(link.href)
        val (url, headers) = if (fileUrl.encodedPath == "/url") {
            val target = redirectTarget(fileUrl.newBuilder().encodedPath("/embed").build(), fileUrl) ?: return emptyList()
            if (target.encodedPath == ALBUM_PATH) return fetchAlbum(target)
            target.checkNotArchive().toString() to pageHeaders
        } else {
            resolveFile(fileUrl) ?: return emptyList()
        }
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = "${link.server} - ${link.label}",
                resolution = link.resolution,
                headers = headers,
                initialized = true,
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized) return video
        val target = video.internalData.toHttpUrlOrNull() ?: return null
        val (url, headers) = catching {
            if (target.encodedPath == ALBUM_FILE_PATH) {
                redirectTarget(target, target)?.let { it.checkNotArchive().toString() to pageHeaders }
            } else {
                resolveFile(resolveGo2Link(video.internalData))
            }
        } ?: return null
        return video.copy(videoUrl = url, headers = headers, initialized = true)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(preferred, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // Season hosters are single links named after their quality.
    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(preferred, ignoreCase = true) }
    }

    // ============================ Index page ==============================

    private fun Element.toDownloadForm(): DownloadForm? {
        val fu = selectFirst("input[name=FU]")?.attr("value").orEmpty()
        if (fu.isEmpty()) return null
        return DownloadForm(
            action = absUrl("action").ifEmpty { DEFAULT_FORM_ACTION },
            fu = fu,
            fn = selectFirst("input[name=FN]")?.attr("value").orEmpty(),
        )
    }

    /** Follows the title's download form through its redirect pages to the page listing every link. */
    private suspend fun fetchIndexPage(page: Document): Document? {
        val form = page.select(DOWNLOAD_ROW_SELECTOR).firstNotNullOfOrNull { it.selectFirst("form")?.toDownloadForm() }
            ?: return null
        val step1 = postForm(form.action, "$baseUrl/", "FU" to form.fu, "FN" to form.fn)
        val step2 = submitNextForm(step1, "FU2", "${form.action.toHttpUrl().resolve("/")}")
        val step3 = submitNextForm(step2, "FU2", step2.location())
        val linkUrl = requestLink(step3) { s, v -> FormBody.Builder().add("s", s).add("v", v).build() }
        val index = client.get(linkUrl, pageHeaders).asJsoup()

        val singleEpisodes = index.select("a[href]").firstOrNull { it.text().contains("Single Episodes", ignoreCase = true) }
            ?.absUrl("href")
            ?.takeIf { it.isNotEmpty() }
            ?: return index
        return catching { client.get(singleEpisodes, pageHeaders).asJsoup() } ?: index
    }

    private fun parseIndexLinks(index: Document): List<IndexLink> {
        val content = index.selectFirst(".entry-content, .site-content") ?: return emptyList()
        var season: String? = null
        var episode: String? = null
        val links = mutableListOf<IndexLink>()
        for (element in content.select("*")) {
            // A link's own line is not a heading: it would carry its episode over to the lines below it.
            if (element.tagName() in HEADER_TAGS && element.selectFirst("a[href*=go2.php]") == null) {
                val text = element.text()
                if (text.length < 50) {
                    val heading = headingKey(text.substringBefore(" : "))
                    when {
                        heading.isSeason() -> {
                            season = heading
                            episode = null
                        }
                        heading.isEpisode() -> episode = heading
                    }
                }
            }

            if (element.tagName() != "a") continue
            val href = element.absUrl("href")
            if (!href.isVideoLink() || links.any { it.href == href } || element.isHidden()) continue

            val line = element.parents().firstOrNull { it.tagName() in LINE_TAGS }?.text().orEmpty()
            val label = line.substringBefore(":").trim().ifEmpty { element.text() }
            // A line labelled like "Epi 1" or "Season 2" is an episode or season of its own.
            val labelKey = headingKey(label)
            links += IndexLink(
                season = season ?: labelKey.takeIf { it.isSeason() },
                episode = episode ?: labelKey.takeIf { it.isEpisode() },
                server = element.text().filter(Char::isLetterOrDigit).ifEmpty { "Server" },
                label = label,
                resolution = resolutionOf(label),
                href = href,
            )
        }
        return links
    }

    // Headings name episode urls, so leave out the file size, which changes when a file is uploaded again.
    private fun headingKey(text: String) = text.replace(SIZE_REGEX, "").trim()

    private fun String.isSeason() = startsWith("season", ignoreCase = true)

    private fun String.isEpisode() = EPISODE_PREFIXES.any { startsWith(it, ignoreCase = true) }

    private fun String.isVideoLink() = contains("go2.php")

    private fun Element.isHidden() = (listOf(this) + parents()).any { HIDDEN_REGEX.containsMatchIn(it.attr("style")) }

    private fun resolutionOf(text: String): Int? {
        if (text.contains("4K", ignoreCase = true) || text.contains("2160")) return 2160
        return RESOLUTION_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    // =========================== Link resolving ===========================

    /** Follows a go2 link through its redirect pages to the page of the file it points to. */
    private suspend fun resolveGo2Link(startUrl: String): HttpUrl {
        val step1 = client.get(startUrl, pageHeaders, CacheControl.FORCE_NETWORK).asJsoup()
        val step2 = submitNextForm(step1, "FU5", startUrl)
        val step3 = submitNextForm(step2, "FU7", step2.location())
        return requestLink(step3) { s, v -> LinkRequest(s, v).toJsonRequestBody() }.toHttpUrl()
    }

    private suspend fun resolveFile(fileUrl: HttpUrl): Pair<String, Headers>? = when {
        fileUrl.encodedPath == "/url" ->
            redirectTarget(fileUrl.newBuilder().encodedPath("/embed").build(), fileUrl)
                ?.takeUnless { it.encodedPath == ALBUM_PATH }
                ?.let { it.checkNotArchive().toString() to pageHeaders }
        fileUrl.host.endsWith(SHAREPOINT_HOST) -> sharePointDownload(fileUrl)
        else -> cloudDownloadLink(fileUrl)?.let { it to pageHeaders }
    }

    /** File pages under `/url` hand out the file, or the album of a season pack, through a redirect. */
    private suspend fun redirectTarget(url: HttpUrl, referer: HttpUrl): HttpUrl? {
        val headers = pageHeaders.newBuilder().set("Referer", referer.toString()).build()
        return noRedirectClient.get(url, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
            it.header("Location")?.let(url::resolve)
        }
    }

    /** Lists the files of a season pack; each one is handed out by a redirect from its own link. */
    private suspend fun fetchAlbum(albumUrl: HttpUrl): List<Video> {
        val page = client.get(albumUrl, pageHeaders, CacheControl.FORCE_NETWORK).asJsoup()
        val files = page.select("div.file-card").mapNotNull { card ->
            val link = card.selectFirst("a.file-dl-link")?.absUrl("href")?.ifEmpty { null } ?: return@mapNotNull null
            val name = card.selectFirst(".file-title")?.text().orEmpty()
            if (name.isEmpty() || ARCHIVE_REGEX.containsMatchIn(name)) return@mapNotNull null
            Video(videoTitle = name, resolution = resolutionOf(name), internalData = link, initialized = false)
        }
        // Only the first file is preferred: the others are the pack's other episodes, not fallbacks for it.
        return files.mapIndexed { idx, video -> if (idx == 0) video.copy(preferred = true) else video }
    }

    /** SharePoint shares download with `download=1`, behind a redirect that sets the session cookie. */
    private suspend fun sharePointDownload(shareUrl: HttpUrl): Pair<String, Headers>? {
        val downloadUrl = shareUrl.newBuilder().setQueryParameter("download", "1").build()
        return noRedirectClient.get(downloadUrl, pageHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            val target = response.header("Location")?.let(downloadUrl::resolve)?.checkNotArchive() ?: return null
            val cookies = response.headers("Set-Cookie").joinToString("; ") { it.substringBefore(";") }
            val headers = pageHeaders.newBuilder().apply { if (cookies.isNotEmpty()) set("Cookie", cookies) }.build()
            target.toString() to headers
        }
    }

    private fun HttpUrl.isArchive() = ARCHIVE_REGEX.containsMatchIn(encodedPath)

    private fun HttpUrl.checkNotArchive(): HttpUrl = if (isArchive()) throw ArchiveException() else this

    private suspend fun cloudDownloadLink(fileUrl: HttpUrl): String? {
        // The first request starts the session the download form needs.
        client.get(fileUrl, pageHeaders, CacheControl.FORCE_NETWORK).close()
        val headers = pageHeaders.newBuilder().set("Referer", fileUrl.toString()).build()
        val body = FormBody.Builder().add("clouddownload", "").build()
        val page = client.post(fileUrl, headers, body).asJsoup()
        val links = page.select("a[href*=r2.cloudflarestorage.com]").mapNotNull { it.absUrl("href").toHttpUrlOrNull() }
        if (links.isNotEmpty() && links.all { it.isArchive() }) throw ArchiveException()
        return links.firstOrNull()?.toString()
    }

    private suspend fun postForm(url: String, referer: String, vararg fields: Pair<String, String>): Document {
        val body = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val headers = pageHeaders.newBuilder().set("Referer", referer).build()
        return client.post(url, headers, body).asJsoup()
    }

    private suspend fun submitNextForm(page: Document, field: String, referer: String): Document {
        val input = page.selectFirst("input[name=$field]") ?: throw Exception("Missing $field")
        val action = input.closest("form")?.absUrl("action")?.ifEmpty { null } ?: throw Exception("Missing form action")
        return postForm(action, referer, field to input.attr("value"))
    }

    /** Sends the page's `sss`/`v` pair to its link API, which answers with the next url. */
    private suspend fun requestLink(page: Document, body: (String, String) -> RequestBody): String {
        val html = page.html()
        val sss = SSS_REGEX.find(html)?.groupValues?.get(1) ?: throw Exception("Missing link token")
        val v = (KEY_REGEX.find(html) ?: TOKEN_REGEX.find(html))?.groupValues?.get(1) ?: throw Exception("Missing link key")
        val pageUrl = page.location().toHttpUrl()
        val apiUrl = pageUrl.resolve(apiPath(html))?.takeIf { it.host == pageUrl.host } ?: throw Exception("Missing link api")
        val headers = pageHeaders.newBuilder()
            .set("Referer", page.location())
            .set("Accept", "application/json, text/plain, */*")
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val link = client.post(apiUrl, headers, body(sss, v)).use { it.body.string().trim() }
        if (!link.startsWith("http")) throw Exception("No link returned")
        return link
    }

    private fun apiPath(html: String): String = BASE64_REGEX.findAll(html)
        .mapNotNull { runCatching { String(Base64.decode(it.groupValues[1], Base64.DEFAULT)) }.getOrNull() }
        .firstOrNull { it.startsWith("/") && !it.startsWith("//") && "/api/" in it }
        ?: throw Exception("Missing link api")

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            default = PREF_SCORE_POSITION_DEFAULT,
            title = "Score display position",
            summary = "%s",
            entries = listOf("Top of description", "Bottom of description", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
        )
    }

    private inline fun <T> catching(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    @Serializable
    private class LinkRequest(val s: String, val v: String)

    private class DownloadForm(val action: String, val fu: String, val fn: String)

    private class IndexLink(
        val season: String?,
        val episode: String?,
        val server: String,
        val label: String,
        val resolution: Int?,
        val href: String,
    ) {
        val key = listOfNotNull(season, episode).joinToString(" - ").ifEmpty { null }

        // A whole season, or a range of episodes like "Epi 1-12", that is uploaded as one pack.
        val isPack = key != null && (episode == null || EPISODE_RANGE_REGEX.containsMatchIn(episode))
    }

    private class ArchiveException : Exception("Archive")

    companion object {
        private const val ANIME_SELECTOR = "div.result-item, article.item:not([id^=post-featured])"
        private const val DOWNLOAD_ROW_SELECTOR = "div#download table tbody tr"
        private const val DEFAULT_FORM_ACTION = "https://search.technews24.site/blog.php"
        private const val SHAREPOINT_HOST = "sharepoint.com"
        private const val ALBUM_PATH = "/album.php"
        private const val ALBUM_FILE_PATH = "/embed.php"

        private val HEADER_TAGS = setOf("span", "p", "strong", "em", "h1", "h2", "h3", "h4", "h5", "h6")
        private val EPISODE_PREFIXES = listOf("epi ", "epi:", "episode")
        private val LINE_TAGS = setOf("p", "li", "div", "h1", "h2", "h3", "h4", "h5", "h6")

        private val PAGINATION_REGEX = Regex("""Page (\d+) of (\d+)""")
        private val NUMBER_REGEX = Regex("""\d+""")
        private val EPISODE_RANGE_REGEX = Regex("""\d+\s*(?:-|to)\s*\d+""", RegexOption.IGNORE_CASE)
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
        private val HIDDEN_REGEX = Regex("""display:\s*none""")
        private val SIZE_REGEX = Regex("""\s*\[[^\]]*\]""")
        private val ARCHIVE_REGEX = Regex("""\.(zip|rar|7z)$""", RegexOption.IGNORE_CASE)
        private val SSS_REGEX = Regex("""var sss = '([^']+)'""")
        private val KEY_REGEX = Regex("""\bv\s*:\s*'([0-9a-f]{10,})'""")
        private val TOKEN_REGEX = Regex("""'([0-9a-f]{10,})'""")
        private val THUMBNAIL_SIZE_REGEX = Regex("""-\d+x\d+(?=\.\w+$)""")
        private val BASE64_REGEX = Regex("""'([A-Za-z0-9+/]{8,}={0,2})'""")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p")

        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_SCORE_POSITION_DEFAULT = "top"
    }
}

private class GenreFilter : AnimeFilter.Select<String>("Genre", GENRES.map { it.first }.toTypedArray()) {
    val selectedValue get() = GENRES[state].second
}

private val GENRES = listOf(
    "All" to "",
    "DC, Marvel or Superhero" to "dc-marvel-or-other-superhero-movies-tv-series",
    "Oscar Winning Movies" to "oscar-winning-movies",
    "Bollywood Hindi" to "bollywood-hindi",
    "English (Hollywood)" to "hollywood-english",
    "Tamil" to "tamil",
    "Telugu" to "telugu",
    "Malayalam" to "malayalam",
    "Kannada" to "kannada",
    "Korean" to "korean",
    "Japanese & Chinese" to "japanese-chinese",
    "Turkish" to "turkish",
    "Spanish" to "spanish",
    "Dual Audio" to "dual-audio",
    "Hindi Dubbed" to "hindi-dubbed",
    "HEVC Collection" to "hevc-collection",
    "Tv & Web Series" to "tv-web-series",
    "Pakistani Movies" to "pakistani-movies",
    "TV Show" to "tv-show",
    "Anime" to "anime",
    "Animation & Cartoon" to "animation",
    "Action" to "action",
    "Adventure" to "adventure",
    "Biography" to "biographical",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Documentary" to "documentary",
    "Drama" to "drama",
    "Fantasy" to "fantasy",
    "Horror" to "horror",
    "Mystery" to "mystery",
    "Psychological" to "psychological",
    "Romance" to "romance",
    "Sci-Fi" to "sci-fi",
    "Thriller" to "thriller",
    "Sports" to "sports",
    "War" to "war",
    "Western" to "western",
)
