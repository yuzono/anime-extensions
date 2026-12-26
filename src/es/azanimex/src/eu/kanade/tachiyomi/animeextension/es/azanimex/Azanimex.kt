package eu.kanade.tachiyomi.animeextension.es.azanimex

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class Azanimex : AniSource() {

    override val supportsLatest = false

    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null) {
            return AnimesPage(listOf(searchByUrl(queryUrl)), false)
        }

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            addQueryParameter("s", query.trim())
            listOfNotNull(
                filters.firstInstanceOrNull<GenreFilter>(),
                filters.firstInstanceOrNull<TypeFilter>(),
                filters.firstInstanceOrNull<VersionFilter>(),
            ).filter { it.selected.isNotEmpty() }
                .forEach { addQueryParameter(it.param, it.selected) }
        }.build()

        val document = client.get(url).useAsJsoup()
        val animes = document.select("li.wp-block-post").mapNotNull(::animeFromElement)
        return AnimesPage(animes, document.hasNextPage())
    }

    private suspend fun searchByUrl(url: HttpUrl): SAnime {
        val slug = url.pathSegments.firstOrNull { it.isNotEmpty() }
        if (url.host != baseUrl.toHttpUrl().host || slug == null) {
            throw Exception("URL no soportada")
        }
        val path = "/$slug/"
        val document = client.get(baseUrl + path).useAsJsoup()
        return animeDetailsParse(document).apply {
            this.url = path
            initialized = true
        }
    }

    private fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst(".wp-block-post-title a") ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = link.text()
            thumbnail_url = element.selectFirst(".wp-block-post-featured-image img")?.imageUrl()
        }
    }

    private fun Document.hasNextPage(): Boolean {
        val pagination = selectFirst(".wp-block-query-pagination-numbers") ?: return false
        val current = pagination.selectFirst(".page-numbers.current")?.text()?.toIntOrNull() ?: return false
        val last = pagination.select("a.page-numbers").mapNotNull { it.text().toIntOrNull() }.maxOrNull() ?: return false
        return last > current
    }

    override fun getFilterList() = getFilters()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private suspend fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.wp-block-post-title")!!.text()
        thumbnail_url = document.selectFirst(".col1-destacada img, .wp-block-post-featured-image img")?.imageUrl()
        genre = document.select(".taxonomy-genero a").joinToString { it.text() }.ifEmpty { null }

        val info = runCatching { fetchInfo(document) }.getOrDefault(emptyMap())
        author = info["Estudio"]
        artist = document.sideValue("Fansub") ?: info["Fansub"]
        status = parseStatus(document.sideValue("Episodios"))

        description = buildString {
            document.selectFirst(".col2-synop")?.text()?.let(::append)

            val extra = buildList {
                document.selectFirst(".taxonomy-tipo a")?.text()?.let { add("Tipo" to it) }
                document.selectFirst(".taxonomy-version a")?.text()?.let { add("Versión" to it) }
                document.sideValue("Episodios")?.let { add("Episodios" to it) }
                INFO_KEYS.forEach { key -> info[key]?.let { add(key to it) } }
            }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                extra.joinTo(this, "\n") { (key, value) -> "$key: $value" }
            }
        }.ifEmpty { null }
    }

    private fun Document.sideValue(label: String): String? = selectFirst("main.col1-main:has(.col1-topspan:containsOwn($label)) + main.col1-maintrans")
        ?.text()
        ?.takeIf { it.isNotEmpty() }

    private fun parseStatus(episodes: String?): Int {
        val (aired, total) = episodes?.split(" de ")?.takeIf { it.size == 2 } ?: return SAnime.UNKNOWN
        val airedCount = aired.trim().toIntOrNull() ?: return SAnime.UNKNOWN
        val totalCount = total.trim().toIntOrNull() ?: return SAnime.ONGOING
        return if (airedCount >= totalCount) SAnime.COMPLETED else SAnime.ONGOING
    }

    /** Reads the lazily loaded "Información" tab. */
    private suspend fun fetchInfo(document: Document): Map<String, String> {
        val tabs = document.selectFirst(".atb-tabs-wrapper[data-atb-config]") ?: return emptyMap()
        val instanceKey = tabs.attr("data-atb-config").parseAs<TabsConfig>().instanceKey
        val tabIndex = tabs.select("button.atb-tab-btn")
            .firstOrNull { it.selectFirst(".atb-tab-label")?.text() == "Información" }
            ?.attr("data-tab-index")
            ?: return emptyMap()

        val url = "$baseUrl/wp-json/ajax-tabs/v1/tab-content".toHttpUrl().newBuilder()
            .addQueryParameter("instance_key", instanceKey)
            .addQueryParameter("tab_index", tabIndex)
            .build()
        val html = client.get(url).parseAs<TabContent>().html

        return Jsoup.parseBodyFragment(html, baseUrl).select(".aij-field").mapNotNull { field ->
            val key = field.selectFirst(".aij-key")?.text() ?: return@mapNotNull null
            val value = field.selectFirst(".aij-val")?.text()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            key to value
        }.toMap()
    }

    // ============================== Episodes ==============================
    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        // A broken mirror shouldn't hide the episodes another mirror still serves.
        val failures = mutableListOf<Exception>()
        val files = document.select("a.col1-boton[href]").flatMap { button ->
            val url = button.absUrl("href").toHttpUrlOrNull() ?: return@flatMap emptyList()
            try {
                when {
                    url.host.endsWith(FIRELOAD_DOMAIN) -> fireloadFiles(url)
                    url.host.endsWith(MEDIAFIRE_DOMAIN) -> mediaFireFiles(url)
                    else -> emptyList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += e
                emptyList()
            }
        }.filter { file -> VIDEO_EXTENSIONS.any { file.name.endsWith(it, ignoreCase = true) } }

        if (files.isEmpty() && failures.isNotEmpty()) throw failures.first()

        // Mirrors keep the same file names, so the cleaned name identifies an episode across hosts.
        val episodes = files.groupBy { it.cleanName.lowercase() }.values
        val numberCounts = episodes.mapNotNull { it.first().episodeNumber }.groupingBy { it }.eachCount()

        return episodes
            .map { sameEpisode ->
                val first = sameEpisode.first()
                val number = first.episodeNumber
                SEpisode.create().apply {
                    url = sameEpisode.map { EpisodeLink(it.host, it.url) }.toJsonString()
                    name = if (number != null && numberCounts[number] == 1) {
                        "Episodio ${number.toString().removeSuffix(".0")}"
                    } else {
                        first.cleanName
                    }
                    episode_number = number ?: -1f
                    date_upload = sameEpisode.maxOf { it.date }
                }
            }
            .sortedWith(compareBy<SEpisode> { it.episode_number < 0 }.thenBy { it.episode_number }.thenBy { it.name })
            .reversed()
    }

    private suspend fun fireloadFiles(url: HttpUrl): List<HostFile> {
        if (url.pathSegments.firstOrNull() != "folder") {
            val name = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() }?.replace('_', ' ')
                ?: client.get(url).useAsJsoup().title().substringBeforeLast(" | ")
            return listOf(HostFile(FIRELOAD, url.toString(), name, 0L))
        }

        // The folder link redirects to a URL that holds the folder's hash.
        val folderPage = client.get(url)
        val hash = folderPage.request.url.pathSegments.getOrNull(1)
        val nodeId = folderPage.use { FIRELOAD_NODE_ID_REGEX.find(it.body.string())?.groupValues?.get(1) }
        if (hash == null || nodeId == null) return emptyList()

        val files = mutableListOf<HostFile>()
        var start = 0
        while (true) {
            val body = FormBody.Builder()
                .add("url_hash", hash)
                .add("nodeId", nodeId)
                .add("pageStart", start.toString())
                .add("perPage", FIRELOAD_PAGE_SIZE.toString())
                .build()
            val listing = client.post(FIRELOAD_LISTING_URL, body).useAsJsoup()
            val items = listing.select("li[dtfullurl]")
            items.mapTo(files) {
                HostFile(
                    host = FIRELOAD,
                    url = it.attr("dtfullurl"),
                    name = it.attr("dtfilename"),
                    date = fireloadDateFormat.tryParse(it.attr("dtuploaddate")),
                )
            }
            val total = listing.selectFirst("#rspTotalResults")?.attr("value")?.toIntOrNull() ?: 0
            start += FIRELOAD_PAGE_SIZE
            if (items.isEmpty() || start >= total) break
        }
        return files
    }

    private suspend fun mediaFireFiles(url: HttpUrl): List<HostFile> {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        return when (segments.firstOrNull()) {
            "folder" -> segments.getOrNull(1)?.let { mediaFireFolder(it, depth = 0) }.orEmpty()
            "file", "view" -> segments.getOrNull(1)?.let { mediaFireFile(it) }.orEmpty()
            // Legacy links (mediafire.com/?key) can point to a file or a folder.
            else -> url.encodedQuery?.substringBefore('&')?.takeIf { it.isNotEmpty() }?.let { key ->
                mediaFireFile(key).ifEmpty { mediaFireFolder(key, depth = 0) }
            }.orEmpty()
        }
    }

    private suspend fun mediaFireFile(quickKey: String): List<HostFile> {
        val url = "$MEDIAFIRE_API/file/get_info.php".toHttpUrl().newBuilder()
            .addQueryParameter("quick_key", quickKey)
            .addQueryParameter("response_format", "json")
            .build()
        val response = client.get(url, ensureSuccess = false)
            .parseAs<MediaFireResponse<MediaFireFileInfoResponse>>().response
        val file = response.fileInfo?.takeIf { response.result == "Success" } ?: return emptyList()
        return listOf(file.toHostFile())
    }

    private suspend fun mediaFireFolder(folderKey: String, depth: Int): List<HostFile> {
        val files = mutableListOf<HostFile>()
        for (contentType in listOf("files", "folders")) {
            if (contentType == "folders" && depth >= MEDIAFIRE_MAX_DEPTH) break
            var chunk = 1
            while (true) {
                val url = "$MEDIAFIRE_API/folder/get_content.php".toHttpUrl().newBuilder()
                    .addQueryParameter("folder_key", folderKey)
                    .addQueryParameter("content_type", contentType)
                    .addQueryParameter("chunk", chunk.toString())
                    .addQueryParameter("response_format", "json")
                    .build()
                val response = client.get(url, ensureSuccess = false)
                    .parseAs<MediaFireResponse<MediaFireFolderResponse>>().response
                val content = response.folderContent?.takeIf { response.result == "Success" } ?: break
                content.files?.mapTo(files) { it.toHostFile() }
                content.folders?.forEach { files += mediaFireFolder(it.folderkey, depth + 1) }
                if (content.moreChunks != "yes") break
                chunk++
            }
        }
        return files
    }

    private fun MediaFireFile.toHostFile() = HostFile(
        host = MEDIAFIRE,
        url = "https://www.mediafire.com/file/$quickkey/file",
        name = filename,
        date = mediaFireDateFormat.tryParse(created),
    )

    override fun getEpisodeUrl(episode: SEpisode): String = episode.links().firstOrNull()?.url ?: super.getEpisodeUrl(episode)

    private fun SEpisode.links(): List<EpisodeLink> = runCatching { url.parseAs<List<EpisodeLink>>() }.getOrDefault(emptyList())

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = episode.links().map {
        Hoster(hosterUrl = it.url, hosterName = it.host, internalData = it.host)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val videoUrl = when (hoster.internalData) {
            FIRELOAD -> fireloadVideoUrl(hoster.hosterUrl)
            MEDIAFIRE -> mediaFireVideoUrl(hoster.hosterUrl)
            else -> null
        } ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = hoster.hosterName, preferred = true))
    }

    private suspend fun fireloadVideoUrl(url: String): String? {
        // The page sets the session cookie the download link needs.
        val page = client.get(url, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val dlink = FIRELOAD_DATA_REGEX.find(page)?.groupValues?.get(1)?.parseAs<FireloadPage>()?.dlink
            ?: return null
        val linkHeaders = headersBuilder().set("Referer", url).build()
        return noRedirectClient.get(dlink, linkHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
            it.header("Location")?.let { location -> it.request.url.resolve(location)?.toString() }
        }
    }

    private suspend fun mediaFireVideoUrl(url: String): String? {
        val document = client.get(url, CacheControl.FORCE_NETWORK).useAsJsoup()
        document.mediaFireDirectUrl()?.let { return it }
        // The button may lead to an intermediate page that starts the download.
        val next = document.selectFirst("a#downloadButton")?.absUrl("href")?.takeIf { it.isNotEmpty() } ?: return null
        return client.get(next, CacheControl.FORCE_NETWORK).useAsJsoup().mediaFireDirectUrl()
    }

    private fun Document.mediaFireDirectUrl(): String? = selectFirst("a#downloadButton")?.absUrl("href")?.takeIf { MEDIAFIRE_DIRECT_REGEX.matches(it) }
        ?: MEDIAFIRE_DIRECT_REGEX.find(html())?.value

    // ============================= Utilities ==============================
    private fun Element.imageUrl(): String? = sequenceOf("data-src", "data-lazy-src", "src")
        .map { absUrl(it) }
        .firstOrNull { it.isNotEmpty() }

    private class HostFile(
        val host: String,
        val url: String,
        val name: String,
        val date: Long,
    ) {
        val cleanName: String = name.substringBeforeLast('.')
            .replace(LEADING_TAG_REGEX, "")
            .replace(TRAILING_TAGS_REGEX, "")
            .trim()

        val episodeNumber: Float? = EPISODE_NUMBER_REGEX.find(cleanName)?.groupValues?.get(1)?.toFloatOrNull()
    }

    companion object {
        private const val FIRELOAD = "Fireload"
        private const val MEDIAFIRE = "MediaFire"
        private const val FIRELOAD_DOMAIN = "fireload.com"
        private const val MEDIAFIRE_DOMAIN = "mediafire.com"
        private const val FIRELOAD_LISTING_URL = "https://www.fireload.com/ajax/_view_folder_v2_file_listing.ajax.php"
        private const val FIRELOAD_PAGE_SIZE = 100
        private const val MEDIAFIRE_API = "https://www.mediafire.com/api/1.5"
        private const val MEDIAFIRE_MAX_DEPTH = 2

        private val VIDEO_EXTENSIONS = listOf(".mp4", ".mkv", ".avi", ".webm")
        private val INFO_KEYS = listOf(
            "Título en inglés",
            "Título en japonés",
            "Sinónimo",
            "Fecha de emisión",
            "Temporada",
            "Duración",
            "Subtítulos",
            "Resolución",
            "Formato",
            "Peso",
        )

        private val FIRELOAD_NODE_ID_REGEX = Regex("""#nodeId'\)\.val\('(\d+)'\)""")
        private val FIRELOAD_DATA_REGEX = Regex("""window\.Fl\s*=\s*(\{.*?\})""")
        private val MEDIAFIRE_DIRECT_REGEX = Regex("""https://download\d*\.mediafire\.com/[^'"\s<>]+""")
        private val LEADING_TAG_REGEX = Regex("""^\s*\[[^\]]*\]\s*""")
        private val TRAILING_TAGS_REGEX = Regex("""(\s*\[[^\]]*\])+\s*$""")
        private val EPISODE_NUMBER_REGEX = Regex("""\s-\s(\d+(?:\.\d+)?)(?:v\d+)?$""")

        private val fireloadDateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.ROOT)
        private val mediaFireDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    }
}
