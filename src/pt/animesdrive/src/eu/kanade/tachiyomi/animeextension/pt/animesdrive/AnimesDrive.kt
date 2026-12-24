package eu.kanade.tachiyomi.animeextension.pt.animesdrive

import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.collections.emptyList

@Source
abstract class AnimesDrive : DooPlay() {

    // ============================== Popular ===============================
    override fun popularAnimeSelector() = ".items.full > article"
    override fun popularAnimeUrl(page: Int) = "$baseUrl/trending"

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.fa-caret-right"

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host in LEGACY_HOSTS) {
            val currentUrl = baseUrl.toHttpUrl().newBuilder().encodedPath(url.encodedPath).build()
            return super.getSearchAnime(page, currentUrl.toString(), filters)
        }
        return super.getSearchAnime(page, query, filters)
    }

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val filterList = if (filters.isEmpty()) getFilterList() else filters

        val orderByFilter = filterList.find { it is OrderByFilter } as? OrderByFilter
        val orderFilter = filterList.find { it is OrderFilter } as? OrderFilter

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            filterList.firstOrNull { it is UriPartFilter && it.state != 0 }?.let {
                val filter = it as UriPartFilter
                addEncodedPathSegments(filter.toUriPart())
            }

            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }

            addPathSegment("")
            addQueryParameter("s", query)

            // order (optional)
            if (orderByFilter != null) addQueryParameter("orderby", orderByFilter.selected)
            if (orderFilter != null) addQueryParameter("order", orderFilter.selected)
        }.build()

        return url.toString()
    }

    // =========================== Anime Details ============================
    override val additionalInfoSelector = "div.wp-content"

    override fun Document.getDescription(): String = select("$additionalInfoSelector p")
        .first { !it.text().contains("Título Alternativo") }
        ?.let { it.text() + "\n" }
        ?: ""

    // ============================== Episodes ==============================
    override fun episodeListSelector(): String = ".episodios-grid > .episode-card"

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val anchor = element.selectFirst(".episode-title a")!!
        val episodeName = anchor.ownText()
        name = "$episodeSeasonPrefix $seasonName x $episodeName"
        episode_number = element.attr("data-episode-number").toFloatOrNull() ?: 0F
        setUrlWithoutDomain(anchor.attr("href"))
    }

    // ============================ Video Links =============================
    override val playerOptionSelector = ".animeq-player__source, ul#playeroptionsul li"

    override fun playerName(player: Element): String {
        val sourceId = player.attr("data-animeq-source")
        val sourceName = player.parents().selectFirst("[data-animeq-switch='$sourceId']")
            ?.attr("data-source-name")
            ?.takeIf { it.isNotBlank() }
            ?: player.selectFirst("span.title")!!.text()

        return sourceName.run {
            when (this.uppercase()) {
                "SD" -> "360p"
                "HD" -> "720p"
                "SD/HD", "SD / HD", "MOBILE / CELULAR" -> "720p"
                "FHD", "FULLHD", "FULLHD / HLS" -> "1080p"
                else -> this
            }
        }
    }

    private val bloggerExtractor by lazy { BloggerExtractor(client) }

    override suspend fun hosterListParse(document: Document): List<Hoster> = document.select(playerOptionSelector).flatMapIndexed { index, player ->
        playerVideoList(player, playerName(player).ifEmpty { "Player ${index + 1}" }, document.location())
    }.toHosterList()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player) ?: fallback(player) ?: return emptyList()

        val videos = when {
            "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers)

            "jwplayer?source=" in url -> {
                val videoUrl = url.toHttpUrl().queryParameter("source") ?: return emptyList()

                val videoHeaders = headers.newBuilder()
                    .add("Accept", "*/*")
                    .add("Host", videoUrl.toHttpUrl().host)
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .set("Referer", "https://${pageUrl.toHttpUrl().host}/")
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

        return videos
    }

    override suspend fun getPlayerUrl(player: Element): String? {
        val iframeUrl = player.selectFirst("iframe")?.attr("abs:src")

        if (!iframeUrl.isNullOrBlank()) return iframeUrl

        val source = player.selectFirst("video source[src], .animeq-player__videojs-host")
        return source?.attr("abs:src")
            ?.ifEmpty { source.attr("data-video-src") }
    }

    private suspend fun fallback(player: Element): String? {
        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", player.attr("data-post"))
            .add("nume", player.attr("data-nume"))
            .add("type", player.attr("data-type"))
            .build()

        return client.post("$baseUrl/wp-admin/admin-ajax.php", body)
            .bodyString()
            .substringAfter("\"embed_url\":\"")
            .substringBefore("\",")
            .replace("\\", "")
            .takeIf(String::isNotBlank)
    }

    // ============================== Filters ===============================
    @Volatile
    private var hasFetchedGenresArray = false

    override val genreFilterHeader = "Apenas um tipo de filtro por vez"
    override fun genresListUrl() = "$baseUrl/wp-json/wp/v2/genres?per_page=100&_fields[]=name&_fields[]=link"

    override fun getFilterList(): AnimeFilterList = if (hasFetchedGenresArray) {
        AnimeFilterList(
            AnimeFilter.Header(genreFilterHeader),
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
    override val animeMenuSelector = ".pag_episodes a:has(.fa-list)"

    override suspend fun getRealAnimeDoc(document: Document): Document {
        val menu = document.selectFirst(animeMenuSelector)
        return if (menu != null) {
            val originalUrl = menu.attr("href")
            val response = client.get(originalUrl, headers)
            response.useAsJsoup()
        } else {
            document
        }
    }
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
        // Old domains: keep in sync with their deeplink in build.gradle.kts
        private val LEGACY_HOSTS = setOf("animesdrive.online")

        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
        private val REGEX_IMAGE_SIZE_SUFFIX by lazy {
            Regex("""-\d+x\d+(?=\.[A-Za-z0-9]+$)""")
        }
    }
}
