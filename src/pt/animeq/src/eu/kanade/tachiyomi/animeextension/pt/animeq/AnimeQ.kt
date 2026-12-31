package eu.kanade.tachiyomi.animeextension.pt.animeq

import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animeextension.pt.animeq.extractors.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeQ : DooPlay() {
    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "article.w_item_a > a, article.w_item_b > a"

    override fun popularAnimeUrl(page: Int) = "$baseUrl/anime"

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.fa-caret-right"

    // =============================== Search ===============================
    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val params = AnimeQFilters.getSearchParameters(filterList)

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            filterList.firstOrNull { it is UriPartFilter && it.state != 0 }?.let {
                addEncodedPathSegments((it as UriPartFilter).toUriPart())
            }

            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }

            addPathSegment("")
            addQueryParameter("s", query)

            params.orderBy?.let { addQueryParameter("orderby", it) }
            params.order?.let { addQueryParameter("order", it) }
        }.build()

        return url.toString()
    }

    // =========================== Anime Details ============================
    override val additionalInfoSelector = "div.wp-content"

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
            val posterImg = requireNotNull(sheader.selectFirst("div.poster > img"))
            thumbnail_url = posterImg.getImageUrl()
            title = posterImg.attr("alt").ifEmpty {
                sheader.selectFirst("div.data > h1")?.text() ?: ""
            }.trim()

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

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val epNum = element.attr("data-episode-number").trim()
        val href = element.selectFirst("a[href]")!!
        val episodeName = element.attr("data-episode-title").trim()
        episode_number = epNum.toFloatOrNull() ?: 0F
        name = "$episodeSeasonPrefix $seasonName x $epNum - $episodeName"
        setUrlWithoutDomain(href.attr("href"))
    }

    // ============================ Video Links =============================
    override val playerOptionSelector = "div.animeq-player__source[data-animeq-source]"

    override fun playerName(player: Element): String {
        val sourceIndex = player.attr("data-animeq-source")
        return (
            player.selectFirst("iframe[title]")?.attr("title")
                ?: player.closest("section.animeq-player")
                    ?.selectFirst("button[data-animeq-switch=$sourceIndex]")
                    ?.attr("data-source-name")
            )
            ?.run {
                when (this.uppercase()) {
                    "SD" -> "360p"
                    "HD" -> "720p"
                    "SD/HD", "SD / HD" -> "720p"
                    "FHD", "FULLHD", "FULLHD / HLS" -> "1080p"
                    else -> this
                }
            } ?: "Player"
    }

    private val bloggerExtractor by lazy { BloggerExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = playerSourceUrl(player)
        if (url.isEmpty() || !url.startsWith("http")) return emptyList()

        val videos = when {
            "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers)
            "jwplayer?source=" in url -> {
                val videoUrl = url.toHttpUrl().queryParameter("source") ?: return emptyList()

                val videoHeaders = headers.newBuilder()
                    .add("Accept", "*/*")
                    .add("Host", videoUrl.toHttpUrl().host)
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .add("Referer", "https://${url.toHttpUrl().host}/")
                    .build()

                return listOf(
                    Video(videoUrl = videoUrl, videoTitle = name, headers = videoHeaders),
                )
            }
            url.contains(".mp4", ignoreCase = true) || "stream.php" in url -> {
                val videoHeaders = headers.newBuilder()
                    .set("Referer", "$baseUrl/")
                    .build()
                listOf(Video(videoTitle = name, videoUrl = url, headers = videoHeaders))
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

        val source = player.selectFirst("video source[src], source[src], video[src], div.animeq-player__videojs-host") ?: return ""
        return source.attr("abs:src")
            .ifBlank { source.attr("data-video-src") }
            .ifBlank { source.attr("src") }
            .replace("&amp;", "&")
    }

    // ============================== Filters ===============================
    @Volatile
    private var hasFetchedGenresArray = false

    override val genreFilterHeader = "Apenas um tipo de filtro por vez"
    override fun genresListUrl() = "$baseUrl/wp-json/wp/v2/genres?per_page=100&_fields[]=name&_fields[]=link"

    override fun getFilterList(): AnimeFilterList = if (hasFetchedGenresArray) {
        AnimeFilterList(
            AnimeFilter.Header(genreFilterHeader),
            AnimeQFilters.AudioFilter(),
            FetchedGenresFilter(genresListMessage, genresArray),
            AnimeFilter.Separator(),
            AnimeQFilters.OrderByFilter(),
            AnimeQFilters.OrderFilter(),
        )
    } else if (fetchGenres) {
        AnimeFilterList(AnimeFilter.Header(genresMissingWarning))
    } else {
        AnimeFilterList()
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

    // ============================= Utilities ==============================
    override val animeMenuSelector = ".pag_episodes .aq-nav-icon:has(.fa-list)"

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending {
                    REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                },
        ).preferFirst { it.videoTitle.contains(quality) }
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
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
