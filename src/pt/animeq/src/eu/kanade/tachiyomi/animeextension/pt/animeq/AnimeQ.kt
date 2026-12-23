package eu.kanade.tachiyomi.animeextension.pt.animeq

import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animeextension.pt.animeq.extractors.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.TimeUnit

@Source
abstract class AnimeQ : DooPlay() {
    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "div.items:not(.featured) article.item"

    override fun popularAnimeUrl(page: Int) = "$baseUrl/trending/page/$page"

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.fa-caret-right"

    override fun latestUpdatesSelector() = "div.items:not(.featured) article.item"

    override fun latestUpdatesFromElement(element: Element): SAnime = popularAnimeFromElement(element).apply {
        element.selectFirst("div.data span.serie")?.text()?.takeIf { it.isNotEmpty() }?.let { title = it }
    }

    // =============================== Search ===============================
    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val params = AnimeQFilters.getSearchParameters(filterList)
        val pathFilter = filterList.filterIsInstance<UriPartFilter>()
            .firstOrNull { it.state != 0 && (query.isBlank() || it !is AnimeQFilters.CatalogFilter) }

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (pathFilter != null) {
                addEncodedPathSegments(pathFilter.toUriPart())
            } else if (query.isBlank()) {
                addPathSegment("anime")
            }

            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }
            addPathSegment("")

            if (query.isNotBlank()) {
                addQueryParameter("s", query)
            } else if (pathFilter == null) {
                params.year?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("catalog_year", it) }
                params.orderBy?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("catalog_order", it) }
            }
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

    override fun animeDetailsParse(document: Document): SAnime {
        val sheader = document.selectFirst("div.sheader")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            val posterImg = sheader.selectFirst("div.poster > img")
            thumbnail_url = posterImg?.getImageUrl()
            title = posterImg?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: sheader.selectFirst("div.data > h1")!!.text()

            genre = sheader.select("div.data div.sgeneros > a")
                .eachText()
                .joinToString()

            val info = document.selectFirst("div#info") ?: return@apply
            description = buildString {
                append(document.getDescription())
                appendLine()
                append(document.getAlternativeTitle())
                additionalInfoItems.forEach { item ->
                    info.getInfo(item)?.let { value -> append(value) }
                }
            }
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListSelector() = "div.episodios-grid > div.episode-card"

    override fun episodeListParse(document: Document): List<SEpisode> {
        val seasonList = document.select(seasonListSelector)
        if (seasonList.isEmpty()) return super.episodeListParse(document)

        val (regular, specials) = seasonList.partition { it.selectFirst("span.se-t")?.text()?.toIntOrNull() != null }
        val episodes = regular.flatMap(::getSeasonEpisodes).toMutableList()
        val specialEpisodes = specials.flatMap(::getSeasonEpisodes)
        if (episodes.zipWithNext().all { (a, b) -> a.episode_number <= b.episode_number }) {
            specialEpisodes.forEach { special ->
                val previous = episodes.indexOfLast { it.episode_number <= special.episode_number }
                episodes.add(previous + 1, special)
            }
        } else {
            episodes.addAll(0, specialEpisodes)
        }
        return episodes.asReversed()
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
    override val playerOptionSelector = "div.animeq-player__source[data-animeq-source], li.dooplay_player_option"

    override fun playerName(player: Element): String {
        val sourceIndex = player.attr("data-animeq-source")
        val quality = (
            player.selectFirst("span.title")?.text()
                ?: player.selectFirst("iframe[title]")?.attr("title")
                ?: player.closest("section.animeq-player")
                    ?.selectFirst("button[data-animeq-switch=$sourceIndex]")
                    ?.attr("data-source-name")
            )
            ?.run {
                when (this.uppercase()) {
                    "SD", "MOBILE / CELULAR" -> "360p"
                    "HD" -> "720p"
                    "SD/HD", "SD / HD" -> "720p"
                    "FHD", "FULLHD", "FULLHD / HLS" -> "1080p"
                    else -> this
                }
            } ?: "Player"

        val server = if (player.hasAttr("data-nume")) "Player ${player.attr("data-nume")}" else serverName(playerSourceUrl(player))
        return if (server == "Blogger") server else "$server - $quality"
    }

    private fun resolutionOf(title: String) = REGEX_QUALITY.find(title)?.groupValues?.get(1)?.toIntOrNull()

    private fun serverName(playerUrl: String): String {
        val url = playerUrl.toHttpUrlOrNull() ?: return "Player"
        val host = (url.queryParameter("source")?.toHttpUrlOrNull() ?: url).host.removePrefix("www.")
        return when {
            host.endsWith("blogger.com") -> "Blogger"
            host == "aniplay.online" -> "AniPlay"
            host == "animes.click" -> "Animesclick"
            host == "mangas.cloud" -> "MangasCloud"
            else -> host.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }

    private val extractorClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val bloggerExtractor by lazy { BloggerExtractor(extractorClient) }
    private val universalExtractor by lazy { UniversalExtractor(extractorClient) }

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = if (player.hasAttr("data-nume")) getPlayerUrl(player).orEmpty() else playerSourceUrl(player)
        if (url.isEmpty() || !url.startsWith("http")) return emptyList()

        val videos = when {
            "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers)
                .map { it.copy(resolution = resolutionOf(it.videoTitle)) }
            "jwplayer?source=" in url -> {
                val videoUrl = url.toHttpUrl().queryParameter("source") ?: return emptyList()

                val videoHeaders = headers.newBuilder()
                    .add("Accept", "*/*")
                    .add("Host", videoUrl.toHttpUrl().host)
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .set("Referer", "https://${url.toHttpUrl().host}/")
                    .build()

                return listOf(
                    Video(videoUrl = videoUrl, videoTitle = name, resolution = resolutionOf(name), headers = videoHeaders),
                )
            }
            listOf(".mp4", ".m3u8", ".mpd").any { url.contains(it, ignoreCase = true) } || "stream.php" in url -> {
                val videoHeaders = headers.newBuilder()
                    .set("Referer", "$baseUrl/")
                    .build()
                listOf(Video(videoTitle = name, videoUrl = url, resolution = resolutionOf(name), headers = videoHeaders))
            }

            else -> emptyList()
        }

        if (videos.isEmpty()) {
            return universalExtractor.videosFromUrl(url, headers, name)
        }
        return videos
    }

    private fun playerSourceUrl(player: Element): String {
        val iframe = player.selectFirst("iframe")
        val iframeUrl = iframe?.attr("abs:data-lazy-src")
            ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }
            ?: iframe?.attr("abs:src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("about:") }

        if (!iframeUrl.isNullOrBlank()) return iframeUrl

        val source = player.selectFirst("video source[src], source[src], video[src], [data-video-src]") ?: return ""
        return source.attr("abs:src")
            .ifBlank { source.attr("abs:data-video-src") }
            .ifBlank { source.attr("src") }
            .replace("&amp;", "&")
    }

    // ============================== Settings ==============================
    override val prefQualityDefault get() = QUALITY_AUTO
    override val prefQualityTitle get() = "Qualidade de vídeo preferida"
    override val prefQualityValues get() = arrayOf(QUALITY_AUTO, "1080p", "720p", "480p", "360p")
    override val prefQualityEntries get() = arrayOf("Automático", "1080p", "720p", "480p", "360p")

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        if (quality == QUALITY_AUTO) return this
        return sortedBy { qualityRank(it.hosterName, quality) }
    }

    private fun qualityRank(title: String, preferred: String): Int {
        val target = preferred.removeSuffix("p").toIntOrNull() ?: return 0
        val resolution = REGEX_QUALITY.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: return Int.MAX_VALUE
        return if (resolution <= target) target - resolution else ABOVE_TARGET_PENALTY + resolution - target
    }

    // ============================== Filters ===============================
    @Volatile
    private var hasFetchedGenresArray = false

    @Volatile
    private var hasRefreshedGenres = false

    override val genreFilterHeader = "Apenas um tipo de filtro por vez"
    override fun genresListUrl() = "$baseUrl/wp-json/wp/v2/genres?per_page=100&_fields[]=name&_fields[]=link"

    override fun getFilterList(): AnimeFilterList {
        if (!hasFetchedGenresArray) restoreGenres()

        val genreFilter = when {
            hasFetchedGenresArray -> FetchedGenresFilter(genresListMessage, genresArray)
            else -> AnimeFilter.Header(genresMissingWarning)
        }

        return AnimeFilterList(
            AnimeFilter.Header(genreFilterHeader),
            AnimeQFilters.CatalogFilter(),
            AnimeQFilters.AudioFilter(),
            genreFilter,
            AnimeFilter.Separator(),
            AnimeQFilters.OrderByFilter(),
            AnimeQFilters.YearFilter(),
        )
    }

    override suspend fun fetchGenresList() {
        if (hasRefreshedGenres) return

        val genres = client.get(genresListUrl()).parseAs<List<GenreDto>>()
        if (genres.isNotEmpty()) {
            useGenres(genres, refreshed = true)
            preferences.edit().putString(PREF_GENRES_KEY, genres.toJsonString()).apply()
        }
    }

    private fun restoreGenres() {
        val saved = preferences.getString(PREF_GENRES_KEY, null) ?: return
        runCatching { useGenres(saved.parseAs<List<GenreDto>>(), refreshed = false) }
            .onFailure { it.printStackTrace() }
    }

    private fun useGenres(genres: List<GenreDto>, refreshed: Boolean) = synchronized(this) {
        if (hasRefreshedGenres && !refreshed) return
        genresArray = genresListParse(genres)
        hasFetchedGenresArray = true
        if (refreshed) hasRefreshedGenres = true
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

    // ============================= Utilities ==============================
    override val animeMenuSelector = "div.pag_episodes div.aq-nav-all a[href] > span.aq-nav-icon"

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        if (quality == QUALITY_AUTO) return preferFirst { true }

        return sortedBy { qualityRank(it.videoTitle, quality) }
            .preferFirst { it.videoTitle.contains(quality) }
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
        private const val PREF_GENRES_KEY = "genres_list"
        private const val QUALITY_AUTO = "auto"
        private const val ABOVE_TARGET_PENALTY = 10_000
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
