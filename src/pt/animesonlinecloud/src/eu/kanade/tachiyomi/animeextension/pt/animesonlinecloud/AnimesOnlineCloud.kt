package eu.kanade.tachiyomi.animeextension.pt.animesonlinecloud

import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animeextension.pt.animesonlinecloud.extractors.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import java.util.concurrent.TimeUnit

@Source
abstract class AnimesOnlineCloud : DooPlay() {
    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "div.items article.item, article.w_item_a, article.w_item_b"

    override fun popularAnimeRequest(page: Int) = GET("$baseUrl/trending/page/$page", headers)

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    // =============================== Latest ===============================
    override fun latestUpdatesSelector() = "div.items article.item, div.content article.item"

    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.fa-caret-right, div.resppages > a > span.fa-chevron-right"

    override fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        val img = element.selectFirst("div.poster > img, img")!!
        val rawUrl = element.selectFirst("div.data h3 a[href], div.poster a[href], a[href]")!!.attr("href")
        setUrlWithoutDomain(rawUrl)
        title = element.selectFirst("div.data span.serie")?.text()
            ?.takeIf { it.isNotEmpty() }
            ?: img.attr("alt").replace(REGEX_EPISODE_TITLE_SUFFIX, "").trim()
        thumbnail_url = img.getImageUrl()
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val page = super.latestUpdatesParse(response)
        return AnimesPage(
            page.animes.distinctBy { it.title.lowercase(Locale.ROOT) },
            page.hasNextPage,
        )
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters

        val orderByFilter = filterList.find { it is OrderByFilter } as? OrderByFilter
        val orderFilter = filterList.find { it is OrderFilter } as? OrderFilter
        val activeUriFilters = filterList.filterIsInstance<UriPartFilter>().filter { it.state != 0 }

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (query.isBlank()) {
                if (activeUriFilters.isNotEmpty()) {
                    activeUriFilters.forEach { filter ->
                        addEncodedPathSegments(filter.toUriPart())
                    }
                } else {
                    addPathSegment("anime")
                }
            }

            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }

            addPathSegment("")
            if (query.isNotBlank()) {
                addQueryParameter("s", query)
            }

            if (orderByFilter != null) addQueryParameter("orderby", orderByFilter.selected)
            if (orderFilter != null) addQueryParameter("order", orderFilter.selected)
        }.build()

        return GET(url.toString(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val isSearchQuery = document.location().toHttpUrlOrNull()?.queryParameter("s") != null
        if (isSearchQuery) {
            val animes = document.select(searchAnimeSelector()).map(::searchAnimeFromElement)
            val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
            return AnimesPage(animes, hasNextPage)
        }

        val animes = document.select(latestUpdatesSelector())
            .map(::latestUpdatesFromElement)
            .distinctBy { it.title.lowercase(Locale.ROOT) }
        val hasNextPage = document.selectFirst(latestUpdatesNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    // =========================== Anime Details ============================
    override val additionalInfoSelector = "div.wp-content"

    override val additionalInfoItems = listOf(
        "Título Original",
        "Pontuação TMDB",
        "Data de Lançamento",
        "Temporadas",
        "Episódios disponíveis",
        "Duração",
    )

    override fun Document.getDescription(): String = select("$additionalInfoSelector p")
        .firstOrNull { !it.text().contains("Título Alternativo") }
        ?.let { it.text().substringAfter("Sinopse: ") + "\n" }
        ?: ""

    fun Document.getAlternativeTitle(): String = select("$additionalInfoSelector p")
        .firstOrNull { it.text().contains("Título Alternativo") }
        ?.let { it.text() + "\n" }
        ?: ""

    override fun getRealAnimeDoc(document: Document): Document {
        if ("/episodio/" in document.location()) {
            val baseHttpUrl = baseUrl.toHttpUrl()
            val animeHttpUrl = document.selectFirst(
                "div.breadcrumbs a[href*='/anime/'], div.aq-nav-all a[href*='/anime/'], p[class*='aq-episode-seo-link'] a[href*='/anime/']",
            )?.attr("abs:href")?.toHttpUrlOrNull()

            if (
                animeHttpUrl != null &&
                animeHttpUrl.scheme == baseHttpUrl.scheme &&
                animeHttpUrl.host == baseHttpUrl.host &&
                animeHttpUrl.toString() != document.location()
            ) {
                return client.newCall(GET(animeHttpUrl.toString(), headers)).execute().useAsJsoup()
            }
        }
        return super.getRealAnimeDoc(document)
    }

    override fun animeDetailsParse(document: Document): SAnime {
        val doc = getRealAnimeDoc(document)
        val sheader = doc.selectFirst("div.sheader")!!
        val poster = sheader.selectFirst("div.poster > img")
        val resolvedTitle = poster?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: sheader.selectFirst("div.data > h1")?.text()?.takeIf { it.isNotEmpty() }
            ?: error("Anime title not found")

        return SAnime.create().apply {
            setUrlWithoutDomain(doc.location())
            title = resolvedTitle
            poster?.let {
                thumbnail_url = it.getImageUrl()
            }

            genre = sheader.select("div.data div.sgeneros > a")
                .eachText()
                .joinToString()

            doc.selectFirst("div#info")?.let { info ->
                description = buildString {
                    append(doc.getDescription())
                    append(doc.getAlternativeTitle())
                    additionalInfoItems.forEach {
                        info.getInfo(it)?.let(::append)
                    }
                }
            }
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListSelector() = "div.episodios-grid > div.episode-card"

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = getRealAnimeDoc(response.useAsJsoup())
        val seasonList = doc.select(seasonListSelector)
        return if (seasonList.isEmpty()) {
            SEpisode.create().apply {
                setUrlWithoutDomain(doc.location())
                episode_number = 1F
                name = episodeMovieText
            }.let(::listOf)
        } else {
            seasonList.asReversed().flatMap(::getSeasonEpisodes)
        }
    }

    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.selectFirst("span.se-t")?.text().orEmpty().ifEmpty { "1" }
        return season.select(episodeListSelector())
            .mapNotNull { element ->
                runCatching {
                    val rawNumber = element.attr("data-episode-number").trim()
                    val sortKey = parseEpisodeSortKey(rawNumber)
                    sortKey to episodeFromElement(element, seasonName)
                }.onFailure { it.printStackTrace() }.getOrNull()
            }
            .sortedWith(
                compareByDescending<Pair<Pair<Int, Int>, SEpisode>> { it.first.first }
                    .thenByDescending { it.first.second },
            )
            .map { it.second }
    }

    private fun parseEpisodeSortKey(rawNumber: String): Pair<Int, Int> {
        val parts = rawNumber.split('-', '.', '_')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return major to minor
    }

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val rawNum = element.attr("data-episode-number").trim()
        val epNum = rawNum.replace('-', '.')
        val href = element.selectFirst("a[href]")!!
        val episodeName = element.attr("data-episode-title").trim()
        episode_number = epNum.toFloatOrNull() ?: 0F
        name = "$episodeSeasonPrefix $seasonName x $epNum - $episodeName"
        setUrlWithoutDomain(href.attr("href"))
    }

    // ============================ Video Links =============================
    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val players = document.select("div.animeq-player__source[data-animeq-source]")
        // WebView embeds only as a fallback
        val videos = players.parallelCatchingFlatMapBlocking { getDirectPlayerVideos(it, allowWebView = false) }
        if (videos.isNotEmpty()) return videos

        return players.parallelCatchingFlatMapBlocking { getDirectPlayerVideos(it, allowWebView = true) }
    }

    private val extractorClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val bloggerExtractor by lazy { BloggerExtractor(extractorClient) }
    private val universalExtractor by lazy { UniversalExtractor(extractorClient) }

    private class PlayerLabel(
        val quality: String?,
        val audioTag: String?,
    ) {
        val displayName: String
            get() = listOfNotNull(quality, audioTag).joinToString(" - ")
    }

    private fun getPlayerLabel(player: Element): PlayerLabel {
        val sourceIndex = player.attr("data-animeq-source")
        val rawName = player.selectFirst("iframe[title]")?.attr("title")
            ?: player.selectFirst("[data-video-title]")?.attr("data-video-title")
            ?: player.closest(".animeq-player")
                ?.selectFirst("button[data-animeq-switch=$sourceIndex]")
                ?.attr("data-source-name")
            ?: return PlayerLabel(quality = null, audioTag = null)

        val upper = rawName.trim().replace(REGEX_WHITESPACE, " ").uppercase(Locale.ROOT)
        val quality = when {
            "FHD" in upper || "FULLHD" in upper || "FULL HD" in upper || "1080" in upper -> "1080p"
            "HD" in upper || "720" in upper -> "720p"
            "SD" in upper || "MOBILE" in upper || "CELULAR" in upper || "360" in upper -> "360p"
            else -> null
        }
        val audioTag = when {
            "DUB" in upper -> "Dublado"
            "LEG" in upper -> "Legendado"
            else -> null
        }
        return PlayerLabel(quality = quality, audioTag = audioTag)
    }

    private fun formatBitrateAndSize(bytes: Long, durationSec: Double = 1440.0, exactDuration: Boolean = false): String? {
        if (bytes <= 0L || durationSec <= 0.0) return null
        val mb = bytes / (1024.0 * 1024.0)
        val mbps = (bytes * 8.0) / durationSec / 1_000_000.0
        val prefix = if (exactDuration) "" else "~"
        return String.format(Locale.US, "%s%.1f Mbps (%.0f MB)", prefix, mbps, mb)
    }

    private fun extractBloggerMetrics(videoUrl: String): String? {
        val httpUrl = videoUrl.toHttpUrlOrNull() ?: return null
        val bytes = httpUrl.queryParameter("clen")?.toLongOrNull() ?: return null
        val dur = httpUrl.queryParameter("dur")?.toDoubleOrNull() ?: 1440.0
        return formatBitrateAndSize(bytes, dur, exactDuration = httpUrl.queryParameter("dur") != null)
    }

    private suspend fun getDirectPlayerVideos(player: Element, allowWebView: Boolean): List<Video> {
        val label = getPlayerLabel(player)
        val url = getPlayerUrl(player)
        if (url.isEmpty() || !url.startsWith("http")) return emptyList()

        if (!allowWebView && "blogger.com" in url) {
            val normalizedUrl = url.replace("draft.blogger.com", "www.blogger.com")
            val bloggerVideos = bloggerExtractor.videosFromUrl(normalizedUrl, headers).map { video ->
                val metrics = extractBloggerMetrics(video.videoUrl)
                val title = buildString {
                    append(video.videoTitle)
                    label.audioTag?.let { append(" - ").append(it) }
                    metrics?.let { append(" · ").append(it) }
                    append(" [Blogger]")
                }
                Video(videoUrl = video.videoUrl, videoTitle = title, headers = video.headers)
            }
            if (bloggerVideos.isNotEmpty()) return bloggerVideos
        }

        if ("jwplayer?source=" in url) {
            val videoUrl = url.toHttpUrlOrNull()?.queryParameter("source") ?: return emptyList()
            val videoHttpUrl = videoUrl.toHttpUrlOrNull() ?: return emptyList()
            val playerHttpUrl = url.toHttpUrlOrNull() ?: return emptyList()
            val videoHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .set("Host", videoHttpUrl.host)
                .set("Origin", "https://${playerHttpUrl.host}")
                .set("Referer", "https://${playerHttpUrl.host}/")
                .build()
            val hostLabel = videoHttpUrl.host.removePrefix("www.").substringBefore('.')
            val title = listOfNotNull(label.displayName.ifEmpty { null }, "[$hostLabel]").joinToString(" ")
            return listOf(Video(videoUrl = videoUrl, videoTitle = title, headers = videoHeaders))
        }

        if (
            url.contains(".mp4", ignoreCase = true) ||
            url.contains(".m3u8", ignoreCase = true) ||
            url.contains(".mpd", ignoreCase = true) ||
            "stream.php" in url
        ) {
            val videoHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .set("Referer", "$baseUrl/")
                .build()
            val hostLabel = url.toHttpUrlOrNull()?.host?.removePrefix("www.")?.substringBefore('.') ?: "Direct"
            val title = listOfNotNull(label.displayName.ifEmpty { null }, "[$hostLabel]").joinToString(" ")
            return listOf(Video(videoTitle = title, videoUrl = url, headers = videoHeaders))
        }

        if (!allowWebView) return emptyList()
        return universalExtractor.videosFromUrl(url, headers, label.displayName)
    }

    private fun getPlayerUrl(player: Element): String {
        val iframe = player.selectFirst("iframe")
        val iframeUrl = iframe?.attr("abs:data-lazy-src")
            ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }
            ?: iframe?.attr("abs:src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }

        if (!iframeUrl.isNullOrBlank()) return iframeUrl

        val videoJsHost = player.selectFirst("[data-video-src]")
        val videoJsUrl = videoJsHost?.attr("abs:data-video-src")
            ?.ifBlank { videoJsHost.attr("data-video-src") }
        if (!videoJsUrl.isNullOrBlank()) return videoJsUrl.replace("&amp;", "&")

        val source = player.selectFirst("video source[src], source[src], video[src]") ?: return ""
        return source.attr("abs:src")
            .ifBlank { source.attr("src") }
            .replace("&amp;", "&")
    }

    // ============================== Filters ===============================
    @Volatile
    private var hasFetchedGenresArray = false

    override val genreFilterHeader = "Apenas um tipo de filtro por vez"
    override fun genresListRequest() = GET("$baseUrl/wp-json/wp/v2/genres?per_page=100&_fields[]=name&_fields[]=link")

    override fun getFilterList(): AnimeFilterList {
        val filters = mutableListOf<AnimeFilter<*>>(
            AnimeFilter.Header(genreFilterHeader),
            SectionFilter(),
            AudioFilter(),
        )

        if (hasFetchedGenresArray) {
            filters += FetchedGenresFilter(genresListMessage, genresArray)
        } else if (fetchGenres) {
            filters += AnimeFilter.Header(genresMissingWarning)
        }

        filters += listOf(
            AnimeFilter.Separator(),
            OrderByFilter(),
            OrderFilter(),
        )

        return AnimeFilterList(filters)
    }

    @Synchronized
    override fun fetchGenresList() {
        if (hasFetchedGenresArray || !fetchGenres) return

        runCatching {
            client.newCall(genresListRequest())
                .execute()
                .parseAs<List<GenreDto>>()
                .let(::genresListParse)
                .let { items ->
                    if (items.isNotEmpty()) {
                        genresArray = items
                        hasFetchedGenresArray = true
                    }
                }
        }.onFailure { it.printStackTrace() }
    }

    fun genresListParse(genres: List<GenreDto>): Array<Pair<String, String>> {
        val items = genres.map {
            val name = it.name
            val value = it.link.substringAfter("$baseUrl/").removeSuffix("/")
            Pair(name, value)
        }.toTypedArray()

        return if (items.isEmpty()) {
            items
        } else {
            arrayOf(Pair(selectFilterText, "")) + items
        }
    }

    private class SectionFilter :
        UriPartFilter(
            "Catálogo",
            arrayOf(
                Pair("Todos", ""),
                Pair("Obras Adicionadas", "anime"),
                Pair("Tendências", "trending"),
                Pair("Filmes", "filme"),
            ),
        )

    private class AudioFilter :
        UriPartFilter(
            "Áudio",
            arrayOf(
                Pair("Todos", ""),
                Pair("Dublado", "tipo/dublado"),
                Pair("Legendado", "tipo/legendado"),
            ),
        )

    private abstract class SelectFilter(
        name: String,
        private val options: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        val selected
            get() = options[state].second
    }

    private class OrderByFilter :
        SelectFilter(
            "Ordenar Por",
            arrayOf(
                Pair("Data de Criação", "date"),
                Pair("Data de Modificação", "modified"),
                Pair("Título", "title"),
            ),
        )

    private class OrderFilter :
        SelectFilter(
            "Ordem",
            arrayOf(
                Pair("Descendente", "desc"),
                Pair("Ascendente", "asc"),
            ),
        )

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!

        return sortedWith(
            compareBy<Video> { "feralhosting" in it.videoUrl || "ccdn" in it.videoUrl }
                .thenByDescending { it.videoTitle.contains(quality) }
                .thenByDescending {
                    REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }
                .thenByDescending { "[Blogger]" in it.videoTitle }
                .thenByDescending {
                    REGEX_MBPS.find(it.videoTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: 0F
                },
        )
    }

    override fun Element.getImageUrl(): String {
        val url = when {
            hasAttr("data-src") -> attr("abs:data-src")
            hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
            hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
            else -> attr("abs:src")
        }

        // Remove the "-<width>x<height>" suffix before the file extension:
        // ex: ".../file-200x300.jpg" -> ".../file.jpg"
        return url.replace(REGEX_IMAGE_SIZE_SUFFIX, "")
    }

    @Serializable
    data class GenreDto(
        val name: String,
        val link: String,
    )

    companion object {
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
        private val REGEX_MBPS by lazy { Regex("""(\d+(?:\.\d+)?)\s*Mbps""") }
        private val REGEX_WHITESPACE by lazy { Regex("""\s+""") }
        private val REGEX_EPISODE_TITLE_SUFFIX by lazy { Regex("""\s+Epis[óo]dio\s+\d+.*$""", RegexOption.IGNORE_CASE) }
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
