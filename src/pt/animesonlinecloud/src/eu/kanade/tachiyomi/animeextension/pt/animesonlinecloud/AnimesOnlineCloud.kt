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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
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
        title = element.selectFirst("div.data span.serie")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: img.attr("alt").replace(REGEX_EPISODE_TITLE_SUFFIX, "").trim()
        thumbnail_url = img.getImageUrl()
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val page = super.latestUpdatesParse(response)
        return AnimesPage(page.animes.distinctBy { it.url }, page.hasNextPage)
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters

        val orderByFilter = filterList.find { it is OrderByFilter } as? OrderByFilter
        val orderFilter = filterList.find { it is OrderFilter } as? OrderFilter

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (query.isBlank()) {
                filterList.firstOrNull { it is UriPartFilter && it.state != 0 }?.let {
                    val filter = it as UriPartFilter
                    addEncodedPathSegments(filter.toUriPart())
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

            // order (optional)
            if (orderByFilter != null) addQueryParameter("orderby", orderByFilter.selected)
            if (orderFilter != null) addQueryParameter("order", orderFilter.selected)
        }.build()

        return GET(url.toString(), headers)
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
            val animeUrl = document.selectFirst(
                "div.breadcrumbs a[href*='/anime/'], div.aq-nav-all a[href*='/anime/'], p[class*='aq-episode-seo-link'] a[href*='/anime/']",
            )?.attr("abs:href")
            if (!animeUrl.isNullOrBlank() && animeUrl != document.location()) {
                return client.newCall(GET(animeUrl, headers)).execute().useAsJsoup()
            }
        }
        return super.getRealAnimeDoc(document)
    }

    override fun animeDetailsParse(document: Document): SAnime {
        val doc = getRealAnimeDoc(document)
        val sheader = doc.selectFirst("div.sheader")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(doc.location())
            sheader.selectFirst("div.poster > img")?.let {
                thumbnail_url = it.getImageUrl()
                title = it.attr("alt").ifEmpty {
                    sheader.selectFirst("div.data > h1")?.text().orEmpty()
                }.trim()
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
            seasonList.flatMap(::getSeasonEpisodes)
                .sortedByDescending { it.episode_number }
        }
    }

    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.selectFirst("span.se-t")?.text()?.trim().orEmpty().ifEmpty { "1" }
        return season.select(episodeListSelector()).mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }
    }

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val epNum = element.attr("data-episode-number").trim().replace('-', '.')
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
        return players.parallelCatchingFlatMapBlocking { player ->
            getDirectPlayerVideos(player)
        }
    }

    private val extractorClient by lazy {
        client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val bloggerHeaders by lazy {
        Headers.Builder()
            .add("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
            .build()
    }

    private val bloggerExtractor by lazy { BloggerExtractor(extractorClient) }
    private val universalExtractor by lazy { UniversalExtractor(extractorClient) }

    private class PlayerLabel(
        val quality: String?,
        val audioTag: String?,
    ) {
        val displayName: String
            get() = listOfNotNull(quality ?: "720p", audioTag).joinToString(" - ")
    }

    private fun getPlayerLabel(player: Element): PlayerLabel {
        val sourceIndex = player.attr("data-animeq-source")
        val rawName = player.selectFirst("iframe[title]")?.attr("title")
            ?: player.selectFirst("[data-video-title]")?.attr("data-video-title")
            ?: player.closest(".animeq-player")
                ?.selectFirst("button[data-animeq-switch=$sourceIndex]")
                ?.attr("data-source-name")
            ?: return PlayerLabel(quality = null, audioTag = null)

        val upper = rawName.trim().uppercase()
        val quality = when {
            "FHD" in upper || "FULLHD" in upper || "1080" in upper -> "1080p"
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
        val httpUrl = runCatching { videoUrl.toHttpUrl() }.getOrNull() ?: return null
        val bytes = httpUrl.queryParameter("clen")?.toLongOrNull() ?: return null
        val dur = httpUrl.queryParameter("dur")?.toDoubleOrNull() ?: 1440.0
        return formatBitrateAndSize(bytes, dur, exactDuration = httpUrl.queryParameter("dur") != null)
    }

    private suspend fun getDirectPlayerVideos(player: Element): List<Video> {
        val label = getPlayerLabel(player)
        val url = getPlayerUrl(player)
        if (url.isEmpty() || !url.startsWith("http")) return emptyList()

        return when {
            "blogger.com" in url -> {
                val normalizedUrl = url.replace("draft.blogger.com", "www.blogger.com")
                bloggerExtractor.videosFromUrl(normalizedUrl, bloggerHeaders).map { video ->
                    val metrics = extractBloggerMetrics(video.videoUrl)
                    val title = buildString {
                        append(video.videoTitle)
                        label.audioTag?.let { append(" - ").append(it) }
                        metrics?.let { append(" · ").append(it) }
                        append(" [Blogger]")
                    }
                    Video(videoUrl = video.videoUrl, videoTitle = title, headers = video.headers)
                }
            }

            "jwplayer?source=" in url -> {
                val videoUrl = url.toHttpUrl().queryParameter("source") ?: return emptyList()
                val videoHeaders = headers.newBuilder()
                    .set("Accept", "*/*")
                    .set("Host", videoUrl.toHttpUrl().host)
                    .set("Origin", "https://${url.toHttpUrl().host}")
                    .set("Referer", "https://${url.toHttpUrl().host}/")
                    .build()
                val hostLabel = videoUrl.toHttpUrl().host.removePrefix("www.").substringBefore('.')
                val title = "${label.displayName} [$hostLabel]"
                listOf(Video(videoUrl = videoUrl, videoTitle = title, headers = videoHeaders))
            }

            url.contains(".mp4", ignoreCase = true) || "stream.php" in url -> {
                val videoHeaders = headers.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", "$baseUrl/")
                    .build()
                val hostLabel = url.toHttpUrl().host.removePrefix("www.").substringBefore('.')
                val title = "${label.displayName} [$hostLabel]"
                listOf(Video(videoTitle = title, videoUrl = url, headers = videoHeaders))
            }

            player.selectFirst("iframe") != null -> {
                universalExtractor.videosFromUrl(url, headers, label.displayName)
            }

            else -> emptyList()
        }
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

    override fun getFilterList(): AnimeFilterList = if (hasFetchedGenresArray) {
        AnimeFilterList(
            AnimeFilter.Header(genreFilterHeader),
            SectionFilter(),
            AudioFilter(),
            FetchedGenresFilter(genresListMessage, genresArray),
            AnimeFilter.Separator(),
            OrderByFilter(),
            OrderFilter(),
        )
    } else if (fetchGenres) {
        AnimeFilterList(AnimeFilter.Header(genresMissingWarning))
    } else {
        AnimeFilterList()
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
        private val REGEX_EPISODE_TITLE_SUFFIX by lazy { Regex("""\s+Epis[óo]dio\s+\d+.*$""", RegexOption.IGNORE_CASE) }
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
