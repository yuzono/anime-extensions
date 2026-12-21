package eu.kanade.tachiyomi.animeextension.es.beatzanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.text.Normalizer

@Source
abstract class BeatZAnime : AniSource() {

    override val supportsLatest = true

    // ============================== Popular ===============================
    // "Top 7 most viewed" marquee on the home page.
    // The marquee duplicates every card for CSS infinite-scroll animation,
    // so popularParse() deduplicates by href.

    private fun popularRequest(page: Int): Request = GET(baseUrl, headers)

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularAnimeSelector(): String = "article.top-views-card"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val anchor = element.selectFirst("a.top-views-poster")!!
        setUrlWithoutDomain(anchor.attr("href"))
        thumbnail_url = anchor.selectFirst("img")?.attr("abs:src")
        title = element.selectFirst("h3.top-views-title")!!.text()
    }

    private fun popularParse(response: Response): AnimesPage {
        val animes = response.useAsJsoup()
            .select(popularAnimeSelector())
            .map { popularAnimeFromElement(it) }
            .distinctBy { it.url }
        return AnimesPage(animes, hasNextPage = false)
    }

    // =============================== Latest ===============================

    private fun latestRequest(page: Int): Request {
        val url = if (page > 1) "$baseUrl/index.php?pagina=$page" else "$baseUrl/"
        return GET(url, headers)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        return AnimesPage(
            document.select(latestUpdatesSelector()).map { latestUpdatesFromElement(it) },
            document.selectFirst(latestUpdatesNextPageSelector()) != null,
        )
    }

    private fun latestUpdatesSelector(): String = ".row > div:has(a.titulo-largo)"

    private fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        with(element.selectFirst("a.titulo-largo")!!) {
            setUrlWithoutDomain(attr("abs:href"))
            title = text()
            thumbnail_url = posterUrl(attr("href"))
        }
    }

    private fun latestUpdatesNextPageSelector(): String = "ul.pagination > li.active + li:not(.disabled)"

    // =============================== Search ===============================

    // The /lista-animes/ page returns all cards in one response. Filtering is
    // applied entirely client-side by JS via data-* attributes on each card.
    // The server ignores any query parameters. We mirror the same logic here.
    //
    // To avoid relying on mutable instance fields (which would break under
    // concurrent source calls), the filter state is encoded into the Request
    // tag as a SearchParams data class and recovered inside searchParse().
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = SearchParams(
            query = query,
            fuente = filters.filterIsInstance<SourceFilter>().firstOrNull()?.getValue() ?: "",
            estado = filters.filterIsInstance<StatusFilter>().firstOrNull()?.getValue() ?: "",
            tipo = filters.filterIsInstance<TypeFilter>().firstOrNull()?.getValue() ?: "",
        )
        return GET("$baseUrl/lista-animes/", headers).newBuilder()
            .tag(SearchParams::class.java, params)
            .build()
    }

    private fun searchAnimeSelector(): String = "div.anime-card"

    private fun searchAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val anchor = element.selectFirst("a.anime-poster-link")!!
        setUrlWithoutDomain(anchor.attr("href"))
        thumbnail_url = anchor.selectFirst("img.anime-poster")?.attr("abs:src")
        title = element.selectFirst("span.overlay-title-link")?.text()
            ?: anchor.attr("title")
    }

    /**
     * Client-side filtering that mirrors the JS on /lista-animes/.
     *
     * Each div.anime-card carries:
     *   data-name   — lowercase, accent-stripped title
     *   data-fuente — "bdrip" or "webrip"
     *   data-estado — "finalizado" or "en emisión"
     *   data-tipo   — "serie" or "pelicula"
     *
     * Both the filter values and the data attributes are accent-normalised
     * before comparison so that e.g. "En Emision" matches "en emisión".
     * Filter state travels from searchRequest via the Request tag to
     * avoid any concurrency issues with mutable instance fields.
     */
    private fun searchParse(response: Response): AnimesPage {
        val params = response.request.tag(SearchParams::class.java) ?: SearchParams()
        val document = response.useAsJsoup()
        val query = params.query.normalizeAccents()
        val fuente = params.fuente.normalizeAccents()
        val estado = params.estado.normalizeAccents()
        val tipo = params.tipo.normalizeAccents()

        val animes = document.select(searchAnimeSelector()).mapNotNull { el ->
            val matchName = query.isEmpty() ||
                el.attr("data-name").normalizeAccents().contains(query)
            val matchFuente = fuente.isEmpty() ||
                el.attr("data-fuente").normalizeAccents() == fuente
            val matchEstado = estado.isEmpty() ||
                el.attr("data-estado").normalizeAccents() == estado
            val matchTipo = tipo.isEmpty() ||
                el.attr("data-tipo").normalizeAccents() == tipo

            if (matchName && matchFuente && matchEstado && matchTipo) {
                searchAnimeFromElement(el)
            } else {
                null
            }
        }
        return AnimesPage(animes, hasNextPage = false)
    }
    private fun searchAnimeNextPageSelector(): String? = null

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SourceFilter(),
        StatusFilter(),
        TypeFilter(),
    )

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime = client.get(baseUrl + anime.url).useAsJsoup().let(::animeDetailsParse)

    private fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst("div.poster-card img")?.absUrl("src")
        genre = document.select("nav.anime-genres a").joinToString { it.text() }.ifEmpty { null }
        status = parseStatus(document.selectFirst("a.poster-status")?.text())
        description = buildString {
            document.selectFirst("section.summary-scroll")?.let { summary ->
                append(summary.textNodes().map { it.text().trim() }.filter(String::isNotEmpty).joinToString("\n\n"))
                summary.selectFirst(".summary-meta")?.let { append("\n\n", it.text()) }
            }
            document.select("div.detail-box dl > div").forEach { item ->
                val label = item.selectFirst("dt")?.text() ?: return@forEach
                val value = item.selectFirst("dd")?.text()?.removePrefix("- ") ?: return@forEach
                append("\n", label, ": ", value)
            }
        }.trim()
        initialized = true
    }

    private fun parseStatus(status: String?): Int {
        val normalized = status?.normalizeAccents() ?: return SAnime.UNKNOWN
        return when {
            "finalizado" in normalized -> SAnime.COMPLETED
            "emision" in normalized || "proceso" in normalized -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    /**
     * The anime page loads its file table from a JSON fragment. Each row has the
     * display name, format, type ("Video", "Audio"…), size and a direct download link;
     * only playable videos are kept.
     *
     * episode.url is the absolute download URL on the file host, so playback needs
     * no extra request.
     */
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val url = "$baseUrl/pages-anime.php".toHttpUrl().newBuilder()
            .addQueryParameter("id", anime.url)
            .addQueryParameter("fragmento", "episodios")
            .build()
        val fragment = client.get(url).parseAs<FragmentDto>().html
        val rows = Jsoup.parseBodyFragment(fragment, baseUrl).select("table tbody tr")

        val episodes = rows.mapIndexedNotNull { index, row ->
            val cells = row.select("td")
            if (cells.size < 5) return@mapIndexedNotNull null

            val format = cells[1].text().lowercase()
            val typeLabel = cells[2].text().lowercase()
            if (typeLabel != "video" && format !in PLAYABLE_FORMATS) return@mapIndexedNotNull null

            val fileUrl = cells[4].selectFirst("a[href]")?.absUrl("href")
                ?.takeIf(String::isNotEmpty)
                ?: return@mapIndexedNotNull null

            val rawName = cells[0].text().ifEmpty { fileUrl.fileName().substringBeforeLast(".") }

            // SxxExx first (e.g. "S01E22"), then bare Exx (e.g. "E01"), then a
            // trailing integer (e.g. "Episode 5"), then the row index.
            val epNumber = EPISODE_SXX_EXX_REGEX.find(rawName)?.groupValues?.get(1)?.toFloatOrNull()
                ?: EPISODE_EXX_REGEX.find(rawName)?.groupValues?.get(1)?.toFloatOrNull()
                ?: EPISODE_TRAILING_INT_REGEX.find(rawName)?.groupValues?.get(1)?.toFloatOrNull()
                ?: (index + 1).toFloat()

            SEpisode.create().apply {
                name = rawName
                url = fileUrl
                episode_number = epNumber
                scanlator = cells[3].text()
            }
        }

        // Movie pages label their single file after the release name, which
        // often differs from the displayed title ("Gotoubun..." vs "5-toubun...",
        // year suffixes); show the movie title instead.
        if (anime.url.startsWith("/ova-peliculas/") && episodes.size == 1) {
            episodes[0].apply {
                name = anime.title
                episode_number = 1F
            }
            return episodes
        }

        // The site scatters rows (e.g. Slime S1 lists eps 03-24, its Especial +
        // OVAs in the middle, then appends eps 01-02 at the end), while its
        // intended layout is the season's regular episodes followed by extras.
        // Mirror that intent with a stable partition: regular episodes ordered
        // by number, then name-detected specials (OVA/Especial/NCOP/NCED…)
        // ordered by number, so the reversed list shows the latest regular
        // episode first and keeps every special grouped after ALL of the
        // season's episodes instead of interleaved with its number-twins.
        // Specials get a sentinel number (-1) so they never collide with real
        // episode numbering in the app's tracking/sorting.
        val regularEpisodes = episodes
            .filter { !SPECIAL_REGEX.containsMatchIn(it.name) }
            .sortedBy { it.episode_number }
        val specialEpisodes = episodes
            .filter { SPECIAL_REGEX.containsMatchIn(it.name) }
            .sortedBy { it.episode_number }
            .onEach { it.episode_number = -1F }

        return (specialEpisodes + regularEpisodes).reversed()
    }

    // ============================ Video Links =============================

    /**
     * episode.url is the full absolute direct-download URL stored during
     * episodeListParse(). No extra HTTP call is required — wrap it in a Video.
     *
     * The Host header is intentionally omitted: OkHttp derives it from the URL
     * automatically, and setting it manually can cause it to appear twice,
     * breaking the request on some CDN configurations.
     */
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = videosForEpisode(episode).toHosterList()

    private fun videosForEpisode(episode: SEpisode): List<Video> {
        val fileUrl = episode.url
        val qualityLabel = RESOLUTION_REGEX.find(episode.name)?.value
            ?: fileUrl.substringAfterLast(".").uppercase()

        val videoHeaders = headersBuilder().apply {
            add("Accept", "video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5")
            add("Referer", "$baseUrl/")
        }.build()

        return listOf(Video(videoUrl = fileUrl, videoTitle = qualityLabel, headers = videoHeaders))
    }

    // ============================= Utilities ==============================

    /**
     * Card images are 16:9 episode stills; the poster art follows the site's
     * slug convention at /img/img-anime/<slug>/<slug>-port.jpg.
     */
    private fun posterUrl(animeUrl: String): String {
        val slug = animeUrl.substringAfterLast('/').removeSuffix(".html")
        return "$baseUrl/img/img-anime/$slug/$slug-port.jpg"
    }

    private fun String.fileName(): String = URLDecoder.decode(substringAfterLast("/"), "UTF-8")

    /**
     * Lowercases and strips combining diacritical marks so that filter values
     * like "En Emision" match HTML data attributes like "en emisión".
     * Mirrors the normalize() helper used by the page's own client-side JS.
     */
    private fun String.normalizeAccents(): String {
        val nfd = Normalizer.normalize(this.lowercase().trim(), Normalizer.Form.NFD)
        return nfd.replace(ACCENTS_REGEX, "")
    }

    // ========================= Data classes / companion ===================

    /** Carries search filter state through the Request tag to avoid mutable instance fields. */
    private data class SearchParams(
        val query: String = "",
        val fuente: String = "",
        val estado: String = "",
        val tipo: String = "",
    )

    companion object {
        private val PLAYABLE_FORMATS = setOf("mp4", "mkv")

        // Episode number extraction — tried in order of specificity.

        /** Matches SxxExx patterns, e.g. "S01E22" → captures "22". */
        private val EPISODE_SXX_EXX_REGEX = Regex("""[Ss]\d+[Ee](\d+)""")

        /** Matches bare Exx patterns, e.g. "E01" → captures "1". */
        private val EPISODE_EXX_REGEX = Regex("""(?<![Ss]\d{1,4})[Ee](\d+)""")

        /** Matches a trailing integer in the name, e.g. "Episode 5" → captures "5". */
        private val EPISODE_TRAILING_INT_REGEX = Regex("""(\d+)\s*$""")

        private val RESOLUTION_REGEX = Regex("""\d{3,4}p""", RegexOption.IGNORE_CASE)

        /**
         * Detects extras by name (vocabulary observed on the site: "OVA",
         * "(OVA)", "Especial(es)", "Película/Pelicula", "NCOP/NCOPV", "NCED"),
         * so they can be grouped after the regular episodes.
         */
        private val SPECIAL_REGEX = Regex(
            """\b(?:oad|ova|especiales|especial|peliculas?|películas?|ncopv|ncop|nced)\b""",
            RegexOption.IGNORE_CASE,
        )

        /** Pre-compiled for reuse in normalizeAccents(); avoids per-call Regex construction. */
        private val ACCENTS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    }
}
