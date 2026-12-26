package eu.kanade.tachiyomi.animeextension.en.animetoki

import android.util.Base64
import android.util.Log
import eu.kanade.tachiyomi.animeextension.en.animetoki.extractors.CloudExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.text.Normalizer
import kotlin.time.Duration.Companion.seconds

@Source
abstract class AnimeToki : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .addInterceptor(SessionWarmUpInterceptor())
        // Drive folder listings can take ~1min server-side to generate.
        .readTimeout(60.seconds)

    override fun headersBuilder(): okhttp3.Headers.Builder = okhttp3.Headers.Builder()
        .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0")

    private val cloudExtractor by lazy { CloudExtractor(client, headers) }

    // Bounds concurrent worker-folder fetches (folder trees are walked in parallel).
    private val workerFetchSemaphore = Semaphore(5)

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("category")
            addPathSegment("anime-series")
            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }
        }.build()
        return GET(url.toString(), headers)
    }

    private fun popularAnimeSelector() = "li.post-item:has(a)"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val link = element.selectFirst(".post-title a, h2 a, h3 a, a.post-thumb, a[aria-label]") ?: element.selectFirst("a")
        if (link != null) {
            val href = link.attr("href")
            setUrlWithoutDomain(if (href.startsWith("http") || href.startsWith("/")) href else "/$href")
            title = element.selectFirst(".post-title")?.text()
                ?: link.attr("aria-label").ifEmpty { link.text() }
        } else {
            setUrlWithoutDomain("")
            title = ""
        }
        thumbnail_url = extractImageUrl(element.selectFirst("img")) ?: DEFAULT_COVER
    }

    private fun popularAnimeNextPageSelector() = ".pages-nav .last-page a"

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val isFirstPage = !response.request.url.pathSegments.contains("page")

        val animes = mutableListOf<SAnime>()

        if (isFirstPage) {
            document.select("#widget_tabs-6-popular .widget-single-post-item").forEach {
                animes.add(popularAnimeFromElement(it))
            }
        }

        document.select(popularAnimeSelector()).forEach {
            animes.add(popularAnimeFromElement(it))
        }

        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("category")
            addPathSegment("ongoing-anime")
            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }
        }.build()
        return GET(url.toString(), headers)
    }

    private fun latestParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select("li.post-item:has(a)").map { popularAnimeFromElement(it) }
        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val category = filters.filterIsInstance<AnimeTokiFilters.CategoryFilter>().firstOrNull()?.toUriPart() ?: ""

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) {
                if (page > 1) {
                    addPathSegment("page")
                    addPathSegment(page.toString())
                }
                addQueryParameter("s", query)
            } else if (category.isNotEmpty()) {
                addPathSegment("category")
                addPathSegment(category)
                if (page > 1) {
                    addPathSegment("page")
                    addPathSegment(page.toString())
                }
            } else {
                if (page > 1) {
                    addPathSegment("page")
                    addPathSegment(page.toString())
                }
            }
        }.build()
        return GET(url.toString(), headers)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(popularAnimeSelector()).map { popularAnimeFromElement(it) }
        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            updatedAnime = client.get(baseUrl + anime.url, headers).use { detailsParse(it) }
                .apply { url = anime.url }
        }
        if (fetchEpisodes) {
            updatedEpisodes = fetchEpisodeList(anime)
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1.post-title.entry-title")!!.text()
            thumbnail_url = extractImageUrl(document.selectFirst("figure.single-featured-image img, meta[property=\"og:image\"]"))
                ?: DEFAULT_COVER
            genre = document.select("span.post-cat-wrap > a.post-cat").joinToString { it.text() }
            val descBuilder = StringBuilder()

            val summary = document.selectFirst(".review-short-summary")?.text()
            if (!summary.isNullOrEmpty()) {
                descBuilder.append(summary).append("\n\n")
            } else {
                document.select(".entry-content > p").forEach {
                    descBuilder.append(it.text()).append("\n\n")
                }
            }

            val infoHtml = document.selectFirst("div.toggle-content")?.html() ?: ""
            if (infoHtml.isNotEmpty()) {
                val infoText = infoHtml.replace(BR_REGEX, "\n").replace(TAG_REGEX, "").trim()
                descBuilder.append(infoText)
            }
            description = descBuilder.toString().trim()

            val normalizedInfoHtml = Normalizer.normalize(infoHtml, Normalizer.Form.NFKD)
            status = parseStatus(normalizedInfoHtml)
            author = STUDIO_REGEX.find(normalizedInfoHtml)?.groupValues?.get(1)?.replace(TAG_REGEX, "")?.replace("⋩", "")?.trim()
            initialized = true
        }
    }

    private fun parseStatus(text: String): Int {
        val lowerText = text.lowercase()
        return when {
            "completed" in lowerText || "finished airing" in lowerText -> SAnime.COMPLETED
            "ongoing" in lowerText || "currently airing" in lowerText || "releasing" in lowerText -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================
    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> = coroutineScope {
        val document = client.get(baseUrl + anime.url, headers).use { it.asJsoup() }

        val cloudLinks = document.select("a[href*=\"cloud.animetoki.com\"], a[href*=\"drive.animetoki.com\"]")
            .distinctBy { it.attr("href") }
            .mapNotNull { link ->
                val attrHref = link.attr("href")
                val href = if (attrHref.startsWith("//")) "https:$attrHref" else attrHref
                val parsedUrl = href.toHttpUrlOrNull() ?: return@mapNotNull null
                if (parsedUrl.scheme == "https" && (parsedUrl.host == "cloud.animetoki.com" || parsedUrl.host == "drive.animetoki.com")) {
                    parsedUrl.toString() to link.text()
                } else {
                    null
                }
            }
        val cloudEpisodes = cloudLinks.map { (url, text) ->
            async {
                try {
                    cloudExtractor.getEpisodesFromCloudUrl(url, text)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e("AnimeToki", "Error fetching cloud episodes: $url", e)
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        val cdnLinks = document.select("a.shortc-button[href]").filterNot {
            val href = it.attr("href")
            href.contains("cloud.animetoki.com") || href.contains("drive.animetoki.com")
        }.distinctBy { it.attr("href") }
        val workerFolders = cdnLinks.mapNotNull { link ->
            val attrHref = link.attr("href")
            val href = if (attrHref.startsWith("//")) {
                "https:$attrHref"
            } else if (attrHref.startsWith("http")) {
                attrHref
            } else {
                link.absUrl("href")
            }
            val parsedUrl = href.toHttpUrlOrNull() ?: return@mapNotNull null
            if (parsedUrl.scheme != "https" && parsedUrl.scheme != "http") return@mapNotNull null
            Triple(parsedUrl, href, link.text())
        }
        val workerEpisodes = workerFolders.map { (parsedUrl, href, text) ->
            async {
                try {
                    val path = parsedUrl.encodedPath
                    if (parsedUrl.host.endsWith(".workers.dev") && (path.endsWith("/") || href.endsWith("/"))) {
                        fetchWorkerEpisodes(parsedUrl.toString(), text)
                    } else {
                        emptyList()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e("AnimeToki", "Error fetching worker episodes: $href", e)
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        val episodes = (cloudEpisodes + workerEpisodes).toMutableList()
        var epNum = 1
        workerFolders.forEach { (parsedUrl, href, text) ->
            val path = parsedUrl.encodedPath
            val isWorkerFolder = parsedUrl.host.endsWith(".workers.dev") && (path.endsWith("/") || href.endsWith("/"))
            if (!isWorkerFolder &&
                (path.endsWith(".mkv") || path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".avi") || parsedUrl.queryParameter("a") == "view")
            ) {
                episodes.add(
                    SEpisode.create().apply {
                        this.url = parsedUrl.toString()
                        val fallbackName = if (text.isNotBlank()) text else "Episode $epNum"
                        name = fallbackName.replace("[AnimeToki] ", "", ignoreCase = true)
                            .replace("[AnimeSakura] ", "", ignoreCase = true).trim()
                        episode_number = epNum.toFloat()
                    },
                )
                epNum++
            }
        }

        var fallbackNum = 1f
        episodes.forEach { episode ->
            if (episode.episode_number <= 0f) {
                episode.episode_number = fallbackNum++
            }
        }
        episodes.reversed()
    }

    private suspend fun fetchWorkerEpisodes(folderUrl: String, prefix: String = ""): List<SEpisode> = fetchWorkerTree(folderUrl, prefix)
        .sortedWith { a, b -> naturalCompare(a.name, b.name) }
        .mapIndexed { index, episode -> episode.apply { episode_number = (index + 1).toFloat() } }

    private suspend fun fetchWorkerTree(folderUrl: String, prefix: String): List<SEpisode> = coroutineScope {
        val folderParsed = folderUrl.toHttpUrlOrNull() ?: return@coroutineScope emptyList()
        if (folderParsed.scheme != "https" || !folderParsed.host.endsWith(".workers.dev")) {
            return@coroutineScope emptyList()
        }
        val doc = try {
            workerFetchSemaphore.withPermit {
                client.get(folderUrl, headers).use { it.asJsoup() }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("AnimeToki", "Error in fetchWorkerEpisodes: $folderUrl", e)
            return@coroutineScope emptyList()
        }
        val folderRoot = folderParsed.encodedPath.substringBefore("/0:/") + if (folderParsed.encodedPath.contains("/0:/")) "/0:/" else ""

        val links = doc.select("a[href]").toList().filter { a ->
            val href = a.attr("href")
            href.isNotBlank() && href != "." && href != ".." && href != "../"
        }.sortedWith { a, b -> naturalCompare(a.text(), b.text()) }

        val videos = links.mapNotNull { a ->
            val href = a.absUrl("href")
            val hrefParsed = href.toHttpUrlOrNull() ?: return@mapNotNull null
            if (hrefParsed.scheme != "https" || hrefParsed.host != folderParsed.host || !hrefParsed.encodedPath.startsWith(folderRoot)) {
                return@mapNotNull null
            }
            val path = hrefParsed.encodedPath
            if (href.endsWith("/") ||
                (!path.endsWith(".mkv") && !path.endsWith(".mp4") && !path.endsWith(".webm") && !path.endsWith(".avi") && hrefParsed.queryParameter("a") != "view")
            ) {
                return@mapNotNull null
            }
            SEpisode.create().apply {
                this.url = href
                val extractedName = a.text().ifEmpty { URLDecoder.decode(href.substringAfterLast("/"), "UTF-8") }
                name = extractedName.replace("[AnimeToki] ", "", ignoreCase = true)
                    .replace("[AnimeSakura] ", "", ignoreCase = true).trim()
                if (prefix.isNotBlank()) {
                    scanlator = prefix
                }
            }
        }

        val subfolders = links.mapNotNull { a ->
            val href = a.absUrl("href")
            val hrefParsed = href.toHttpUrlOrNull() ?: return@mapNotNull null
            if (hrefParsed.scheme == "https" && hrefParsed.host == folderParsed.host && hrefParsed.encodedPath.startsWith(folderRoot) && href.endsWith("/")) {
                val newPrefix = if (prefix.isNotBlank()) "$prefix / ${a.text()}" else a.text()
                href to newPrefix
            } else {
                null
            }
        }.map { (href, newPrefix) ->
            async {
                try {
                    fetchWorkerTree(href, newPrefix)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e("AnimeToki", "Error traversing worker folder: $href", e)
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        videos + subfolders
    }

    // ========================= Hosters & Videos =========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // Episode urls are already direct stream/download urls, no hoster page to scrape.
        return listOf(
            Hoster(
                hosterName = episode.name,
                internalData = episode.url,
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val quality = hoster.hosterName
        return if (url.contains("cloud.animetoki.com") || url.contains("drive.animetoki.com")) {
            listOf(Video(videoUrl = url, videoTitle = quality, headers = getVideoHeaders(url)))
        } else if (url.contains("workers.dev")) {
            val resolvedUrl = resolveWorkerUrl(url)
            listOf(Video(videoUrl = resolvedUrl, videoTitle = quality, headers = getVideoHeaders(resolvedUrl)))
        } else {
            val cleanUrl = try {
                url.toHttpUrl().newBuilder().removeAllQueryParameters("a").build().toString()
            } catch (e: Exception) {
                url
            }
            listOf(Video(videoUrl = cleanUrl, videoTitle = quality, headers = getVideoHeaders(cleanUrl)))
        }
    }

    private fun getVideoHeaders(url: String): okhttp3.Headers {
        val builder = headers.newBuilder()
        try {
            val cookies = client.cookieJar.loadForRequest(url.toHttpUrl())
            if (cookies.isNotEmpty()) {
                builder.add("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" })
            }
        } catch (e: Exception) {
            // Ignore
        }
        return builder.build()
    }

    private suspend fun resolveWorkerUrl(url: String): String {
        return try {
            val parsed = url.toHttpUrl()
            if (!parsed.host.contains("workers.dev")) {
                return parsed.newBuilder().removeAllQueryParameters("a").build().toString()
            }

            val path = parsed.encodedPath.removeSuffix("/")
            val parentPath = path.substringBeforeLast("/") + "/"
            val fileName = URLDecoder.decode(path.substringAfterLast("/"), "UTF-8")

            val parentUrl = parsed.newBuilder()
                .encodedPath(parentPath)
                .removeAllQueryParameters("a")
                .addQueryParameter("a", "view")
                .build()

            val files = client.post(parentUrl.toString(), headers).parseAs<WorkerFileResponse>().files
            files.forEach { file ->
                if (file.name == fileName) {
                    val encodedName = Base64.encodeToString(fileName.toByteArray(), Base64.DEFAULT or Base64.NO_WRAP)
                    return parsed.newBuilder()
                        .encodedPath("/")
                        .query(null)
                        .addQueryParameter("a", "download")
                        .addQueryParameter("id", file.id)
                        .addQueryParameter("name", encodedName)
                        .fragment(fileName)
                        .build().toString()
                }
            }
            url
        } catch (e: Exception) {
            Log.e("AnimeToki", "Error resolving worker url: $url", e)
            url
        }
    }

    private fun extractImageUrl(element: Element?): String? {
        val raw = when (element?.tagName()) {
            "meta" -> element.attr("content")
            else -> element?.absUrl("data-src")?.ifEmpty { element.absUrl("src") }?.ifEmpty {
                element.attr("data-src").ifEmpty { element.attr("src") }
            }
        } ?: return null
        val url = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> baseUrl + raw
            else -> raw
        }
        return if (url.startsWith("data:") || url.isBlank()) null else url
    }

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = AnimeTokiFilters.getFilterList()

    companion object {
        private const val DEFAULT_COVER = "https://animetoki.com/wp-content/uploads/2025/04/cropped-img_20250430_220309281.webp"
        private val BR_REGEX = "(?i)<br[^>]*>".toRegex()
        private val TAG_REGEX = Regex("<[^>]*>")
        private val STUDIO_REGEX = Regex("(?i)studios?\\s*[\\p{Punct}⋩]*\\s*(.*?)(?:<br>|$)")
    }
}
