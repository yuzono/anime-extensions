package eu.kanade.tachiyomi.animeextension.pt.animesonlinecloud

import aniyomi.lib.bloggerextractor.BloggerExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.pt.animesonlinecloud.extractors.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import java.util.concurrent.TimeUnit

@Source
abstract class AnimesOnlineCloud : DooPlay() {
    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "div.items article.item, article.w_item_a, article.w_item_b"

    override fun popularAnimeUrl(page: Int) = "$baseUrl/trending/page/$page"

    override fun popularAnimeFromElement(element: Element) = latestUpdatesFromElement(element)

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    // =============================== Latest ===============================
    override fun latestUpdatesSelector() = "div.items article.item, div.content article.item"

    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.fa-caret-right, div.resppages > a > span.fa-chevron-right"

    override fun latestUpdatesParse(document: Document): AnimesPage {
        val page = super.latestUpdatesParse(document)
        return AnimesPage(page.animes.distinctBy { it.title.lowercase(Locale.ROOT) }, page.hasNextPage)
    }

    override fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        val img = element.selectFirst("div.poster > img, img")!!
        val rawUrl = element.selectFirst("div.data h3 a[href], div.poster a[href], a[href]")!!.attr("href")
        setUrlWithoutDomain(rawUrl)
        title = element.selectFirst("div.data span.serie")?.text()
            ?.takeIf { it.isNotEmpty() }
            ?: img.attr("alt").replace(REGEX_EPISODE_TITLE_SUFFIX, "").trim()
        thumbnail_url = img.getImageUrl()
    }

    // =============================== Search ===============================
    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val filterList = if (filters.isEmpty()) getFilterList() else filters

        val orderByFilter = filterList.find { it is OrderByFilter } as? OrderByFilter
        val orderFilter = filterList.find { it is OrderFilter } as? OrderFilter

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (query.isBlank()) {
                val activeUriFilter = filterList.filterIsInstance<UriPartFilter>()
                    .firstOrNull { it.state != 0 && it.toUriPart().isNotEmpty() }
                if (activeUriFilter == null) {
                    addPathSegment("anime")
                } else {
                    addEncodedPathSegments(activeUriFilter.toUriPart())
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

        return url.toString()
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

    override suspend fun getRealAnimeDoc(document: Document): Document {
        if ("/episodio/" in document.location()) {
            val baseHttpUrl = baseUrl.toHttpUrlOrNull()
            val animeUrl = document.selectFirst(
                "div.breadcrumbs a[href*='/anime/'], div.aq-nav-all a[href*='/anime/'], p[class*='aq-episode-seo-link'] a[href*='/anime/']",
            )?.attr("abs:href")
            val targetHttpUrl = animeUrl?.toHttpUrlOrNull()
            val isSameOrigin = baseHttpUrl != null &&
                targetHttpUrl != null &&
                targetHttpUrl.scheme == baseHttpUrl.scheme &&
                targetHttpUrl.host == baseHttpUrl.host
            if (isSameOrigin && animeUrl != document.location()) {
                return client.get(animeUrl).useAsJsoup()
            }
        }
        return super.getRealAnimeDoc(document)
    }

    override fun animeDetailsParse(document: Document): SAnime {
        val sheader = document.selectFirst("div.sheader")!!
        val poster = sheader.selectFirst("div.poster > img")
        val resolvedTitle = poster?.attr("alt")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: sheader.selectFirst("div.data > h1")?.text()
                ?.takeIf { it.isNotEmpty() }
            ?: error("Could not parse anime title")

        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            title = resolvedTitle
            thumbnail_url = poster?.getImageUrl()
            if ("/filme/" in document.location()) status = SAnime.COMPLETED
            genre = sheader.select("div.data div.sgeneros > a")
                .eachText()
                .joinToString()

            document.selectFirst("div#info")?.let { info ->
                description = buildString {
                    append(document.getDescription())
                    append(document.getAlternativeTitle())
                    additionalInfoItems.forEach {
                        info.getInfo(it)?.let(::append)
                    }
                }
            }
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListSelector() = "div.episodios-grid > div.episode-card"

    override fun episodeListParse(document: Document): List<SEpisode> {
        val seasonList = document.select(seasonListSelector)
        if (seasonList.isEmpty()) {
            return SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                episode_number = 1F
                name = episodeMovieText
            }.let(::listOf)
        }

        val (regular, specials) = seasonList.partition { getSeasonName(it).toIntOrNull() != null }
        val episodes = regular.sortedBy { getSeasonName(it).toInt() }
            .flatMap(::getSeasonEpisodes)
            .toMutableList()
        specials.flatMap(::getSeasonEpisodes).forEach { special ->
            val previous = episodes.indexOfLast { it.episode_number <= special.episode_number }
            episodes.add(previous + 1, special)
        }
        return episodes.asReversed()
    }

    private fun getSeasonName(season: Element): String = season.selectFirst("span.se-t")?.text().orEmpty().ifEmpty { "1" }

    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = getSeasonName(season)
        return season.select(episodeListSelector()).mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }.sortedBy { it.episode_number }
    }

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val rawEpNum = element.attr("data-episode-number").trim()
        val epNum = rawEpNum.replace('-', '.')
        val href = element.selectFirst("a[href]")!!
        val episodeName = element.attr("data-episode-title").trim()
        episode_number = epNum.toFloatOrNull() ?: 0F
        name = if (episodeName.isNotEmpty()) {
            "$episodeSeasonPrefix $seasonName x $epNum - $episodeName"
        } else {
            "$episodeSeasonPrefix $seasonName x $epNum"
        }
        setUrlWithoutDomain(href.attr("href"))
    }

    // ============================ Video Links =============================
    override val playerOptionSelector = "div.animeq-player__source[data-animeq-source]"

    override suspend fun hosterListParse(document: Document): List<Hoster> {
        val players = document.select(playerOptionSelector).onEach { player ->
            val index = player.attr("data-animeq-source")
            player.closest(".animeq-player")
                ?.selectFirst("button[data-animeq-switch=$index]")
                ?.let { player.attr("data-source-name", it.attr("data-source-name")) }
        }
        val preferred = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        val sorted = if (preferred == QUALITY_AUTO) {
            players
        } else {
            players.sortedBy { qualityRank(getPlayerLabel(it).quality.orEmpty(), preferred) }
        }
        val available = sorted.parallelMapNotNull { player -> player.takeUnless { isMissingVideo(it) } }
        return available.sortedBy(::needsWebView).map { player ->
            val hoster = playerHoster(player, playerName(player), document.location())
            Hoster(hosterName = hoster.hosterName, internalData = hoster.internalData, lazy = needsWebView(player))
        }
    }

    private suspend fun isMissingVideo(player: Element): Boolean {
        val url = getPlayerUrlSync(player)?.toHttpUrlOrNull() ?: return false
        if (RESOLVE_API_DOMAINS.none { url.host == it || url.host.endsWith(".$it") }) return false
        val hash = url.fragment ?: return false

        return runCatching {
            val apiUrl = url.newBuilder()
                .encodedPath("/api/public/resolve")
                .fragment(null)
                .addQueryParameter("file1", hash)
                .addQueryParameter("host", url.host)
                .build()
            val apiHeaders = headers.newBuilder()
                .set("Referer", "https://${url.host}/")
                .set("X-Forwarded-Host", url.host)
                .build()
            extractorClient.get(apiUrl, apiHeaders, ensureSuccess = false)
                .parseAs<ResolveDto>()
                .error == "not found"
        }.getOrDefault(false)
    }

    private fun needsWebView(player: Element): Boolean {
        val url = getPlayerUrlSync(player) ?: return false
        return "blogger.com" !in url && "jwplayer?source=" !in url && !isDirectMedia(url)
    }

    private fun isDirectMedia(url: String) = url.contains(".mp4", ignoreCase = true) ||
        url.contains(".m3u8", ignoreCase = true) ||
        url.contains(".mpd", ignoreCase = true) ||
        "stream.php" in url

    override fun playerName(player: Element): String {
        val server = getPlayerUrlSync(player)?.let(::serverName) ?: "Player"
        return listOfNotNull(server, getPlayerLabel(player).audioTag).joinToString(" - ")
    }

    private fun serverName(playerUrl: String): String {
        val url = playerUrl.toHttpUrlOrNull() ?: return "Player"
        val host = (url.queryParameter("source")?.toHttpUrlOrNull() ?: url).host.removePrefix("www.")
        return host.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    private val extractorClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val bloggerExtractor by lazy { BloggerExtractor(extractorClient) }
    private val universalExtractor by lazy { UniversalExtractor(extractorClient) }
    private val playlistUtils by lazy { PlaylistUtils(extractorClient, headers) }

    private class PlayerLabel(
        val quality: String?,
        val audioTag: String?,
    )

    private fun getPlayerLabel(player: Element): PlayerLabel {
        val rawName = player.selectFirst("iframe[title]")?.attr("title")
            ?: player.selectFirst("[data-video-title]")?.attr("data-video-title")
            ?: player.attr("data-source-name")

        val upper = rawName.replace(REGEX_WHITESPACE, " ").trim().uppercase(Locale.ROOT)
        val quality = when {
            "FULL HD" in upper || "FHD" in upper || "FULLHD" in upper || "1080" in upper -> "1080p"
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

    private fun videoTitle(server: String, quality: String?, audioTag: String?) = listOfNotNull(server, quality, audioTag).joinToString(" - ")

    private fun hlsVideos(url: String, referer: String, server: String, audioTag: String?): List<Video> = runCatching {
        playlistUtils.extractFromHls(url, referer, videoNameGen = { videoTitle(server, it, audioTag) })
    }.getOrDefault(emptyList())

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val label = getPlayerLabel(player)
        val url = getPlayerUrl(player) ?: return emptyList()
        if (url.isEmpty() || !url.startsWith("http")) return emptyList()

        val server = name.substringBefore(" - ")
        val title = videoTitle(server, label.quality, label.audioTag)

        val videos = when {
            "blogger.com" in url -> {
                val normalizedUrl = url.replace("draft.blogger.com", "www.blogger.com")
                bloggerExtractor.videosFromUrl(normalizedUrl, headers).map { video ->
                    val quality = video.videoTitle.removePrefix("Blogger - ")
                    Video(videoUrl = video.videoUrl, videoTitle = videoTitle(server, quality, label.audioTag), headers = video.headers)
                }
            }

            "jwplayer?source=" in url -> {
                val videoUrl = url.toHttpUrlOrNull()?.queryParameter("source") ?: return emptyList()
                val videoHost = videoUrl.toHttpUrlOrNull()?.host ?: return emptyList()
                val videoHeaders = headers.newBuilder()
                    .set("Accept", "*/*")
                    .set("Host", videoHost)
                    .set("Origin", "https://${url.toHttpUrl().host}")
                    .set("Referer", "https://${url.toHttpUrl().host}/")
                    .build()
                val hls = if (".m3u8" in videoUrl) hlsVideos(videoUrl, "https://${url.toHttpUrl().host}/", server, label.audioTag) else emptyList()
                hls.ifEmpty { listOf(Video(videoUrl = videoUrl, videoTitle = title, headers = videoHeaders)) }
            }

            isDirectMedia(url) -> {
                val videoHeaders = headers.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", "$baseUrl/")
                    .build()
                val hls = if (".m3u8" in url) hlsVideos(url, "$baseUrl/", server, label.audioTag) else emptyList()
                hls.ifEmpty { listOf(Video(videoUrl = url, videoTitle = title, headers = videoHeaders)) }
            }

            else -> emptyList()
        }

        if (videos.isNotEmpty()) return videos

        return universalExtractor.videosFromUrl(url, headers, server, label.quality)
    }

    override suspend fun getPlayerUrl(player: Element): String? = getPlayerUrlSync(player)

    private fun getPlayerUrlSync(player: Element): String? {
        val iframe = player.selectFirst("iframe")
        val iframeUrl = iframe?.attr("abs:data-lazy-src")
            ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }
            ?: iframe?.attr("abs:src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }

        if (!iframeUrl.isNullOrBlank()) {
            return iframeUrl.toHttpUrlOrNull()?.queryParameter("link")?.takeIf { "blogger.com" in it } ?: iframeUrl
        }

        val videoJsHost = player.selectFirst("[data-video-src]")
        val videoJsUrl = videoJsHost?.attr("abs:data-video-src")
            ?.ifBlank { videoJsHost.attr("data-video-src") }
        if (!videoJsUrl.isNullOrBlank()) return videoJsUrl.replace("&amp;", "&")

        val source = player.selectFirst("video source[src], source[src], video[src]") ?: return null
        return source.attr("abs:src")
            .ifBlank { source.attr("src") }
            .replace("&amp;", "&")
            .takeIf { it.isNotBlank() }
    }

    override val prefQualityDefault get() = QUALITY_AUTO
    override val prefQualityTitle get() = "Qualidade de vídeo preferida"
    override val prefQualityValues get() = arrayOf(QUALITY_AUTO, "1080p", "720p", "360p")
    override val prefQualityEntries get() = arrayOf("Automático", "1080p", "720p", "360p")

    private fun qualityRank(title: String, preferred: String): Int {
        val target = preferred.removeSuffix("p").toIntOrNull() ?: return 0
        val resolution = REGEX_QUALITY.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: return Int.MAX_VALUE
        return if (resolution <= target) target - resolution else ABOVE_TARGET_PENALTY + resolution - target
    }

    // ============================== Filters ===============================
    @Volatile
    private var hasFetchedGenresArray = false

    override val genreFilterHeader = "Apenas um tipo de filtro por vez"
    override fun genresListUrl() = "$baseUrl/wp-json/wp/v2/genres?per_page=100&_fields[]=name&_fields[]=link"

    override fun getFilterList(): AnimeFilterList {
        val filters = mutableListOf<AnimeFilter<*>>(
            AnimeFilter.Header(genreFilterHeader),
            SectionFilter(),
            AudioFilter(),
        )
        if (hasFetchedGenresArray) {
            filters.add(FetchedGenresFilter(genresListMessage, genresArray))
        } else if (fetchGenres) {
            filters.add(AnimeFilter.Header(genresMissingWarning))
        }
        filters.add(AnimeFilter.Separator())
        filters.add(OrderByFilter())
        filters.add(OrderFilter())
        return AnimeFilterList(filters)
    }

    override suspend fun fetchGenresList() {
        if (hasFetchedGenresArray) return

        val items = client.get(genresListUrl())
            .parseAs<List<GenreDto>>()
            .let(::genresListParse)
        if (items.isNotEmpty()) {
            genresArray = items
            hasFetchedGenresArray = true
        }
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
        if (quality == QUALITY_AUTO) return preferFirst { true }

        return sortedWith(
            compareBy<Video> { "feralhosting" in it.videoUrl || "ccdn" in it.videoUrl }
                .thenBy { qualityRank(it.videoTitle, quality) },
        ).preferFirst { it.videoTitle.contains(quality) }
    }

    override fun Element.getImageUrl(): String {
        val url = when {
            hasAttr("data-src") -> attr("abs:data-src")
            hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
            hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
            else -> attr("abs:src")
        }

        return url.replace(REGEX_IMAGE_SIZE_SUFFIX, "")
    }

    @Serializable
    data class GenreDto(
        val name: String,
        val link: String,
    )

    @Serializable
    private class ResolveDto(val error: String? = null)

    companion object {
        private const val QUALITY_AUTO = "auto"
        private val RESOLVE_API_DOMAINS = listOf("animeshd.cloud", "strp2p.com", "rpmhub.site")
        private const val ABOVE_TARGET_PENALTY = 10_000
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
        private val REGEX_WHITESPACE by lazy { Regex("""\s+""") }
        private val REGEX_EPISODE_TITLE_SUFFIX by lazy { Regex("""\s+Epis[óo]dio\s+\d+.*$""", RegexOption.IGNORE_CASE) }
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
