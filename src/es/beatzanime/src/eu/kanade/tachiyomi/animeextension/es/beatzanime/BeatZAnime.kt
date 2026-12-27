package eu.kanade.tachiyomi.animeextension.es.beatzanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.text.Normalizer

@Source
abstract class BeatZAnime : AniSource() {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    // "Top 7 most viewed" on the home page. The marquee repeats every card for
    // its infinite scroll animation, hence the distinctBy.
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val animes = client.get("$baseUrl/").useAsJsoup()
            .select("article.top-views-card")
            .map { element ->
                SAnime.create().apply {
                    val anchor = element.selectFirst("a.top-views-poster")!!
                    setUrlWithoutDomain(anchor.absUrl("href"))
                    thumbnail_url = anchor.selectFirst("img")?.absUrl("src")
                    title = element.selectFirst("h3.top-views-title")!!.text()
                }
            }
            .distinctBy { it.url }
        return AnimesPage(animes, hasNextPage = false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page > 1) "$baseUrl/index.php?pagina=$page" else "$baseUrl/"
        val document = client.get(url).useAsJsoup()
        val animes = document.select("div.card a.titulo-largo").map { anchor ->
            SAnime.create().apply {
                setUrlWithoutDomain(anchor.absUrl("href"))
                title = anchor.text()
                thumbnail_url = posterUrl(this.url)
            }
        }
        return AnimesPage(animes, document.selectFirst("ul.pagination > li.active + li:not(.disabled)") != null)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.takeIf { it.host.removePrefix("www.") == baseUrl.toHttpUrl().host.removePrefix("www.") }?.let { url ->
            if (url.pathSegments.size != 2 || url.pathSegments[0] !in ANIME_SECTIONS) throw Exception("Unsupported url")
            val anime = fetchDetails(SAnime.create().apply { this.url = url.encodedPath })
            return AnimesPage(listOf(anime), false)
        }

        val url = "$baseUrl/lista-animes/".toHttpUrl().newBuilder().apply {
            query.trim().takeIf(String::isNotEmpty)?.let { addQueryParameter("buscar", it) }
            filters.forEach { filter ->
                when (filter) {
                    is UriPartFilter -> filter.getValue().takeIf(String::isNotEmpty)?.let { addQueryParameter(filter.param, it) }
                    is GenreFilter -> filter.state.filter { it.state }.forEach { addQueryParameter("genero[]", it.name) }
                    else -> {}
                }
            }
            if (page > 1) addQueryParameter("pagina", page.toString())
        }.build()

        val document = client.get(url).useAsJsoup()
        val animes = document.select("div.anime-card a.anime-card-link").map(::searchAnimeFromElement)
        return AnimesPage(animes, document.selectFirst("a[rel=next]") != null)
    }

    private fun searchAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        thumbnail_url = element.selectFirst("img.anime-poster")?.absUrl("src")
        title = element.selectFirst(".anime-card-title")!!.text()
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SourceFilter(),
        StatusFilter(),
        TypeFilter(),
        GenreFilter(),
    )

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime = client.get(baseUrl + anime.url).useAsJsoup()
        .let(::animeDetailsParse)
        .apply { url = anime.url }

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

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val related = client.get(baseUrl + anime.url).useAsJsoup()
            .select("div.related-list a.related-link")
            .map { element ->
                SAnime.create().apply {
                    setUrlWithoutDomain(element.absUrl("href"))
                    title = element.attr("title").ifEmpty { element.text() }
                    thumbnail_url = element.selectFirst("img")?.absUrl("src")
                }
            }
            .filter { it.url != anime.url && it.title.isNotEmpty() }
        return if (related.isEmpty()) emptyList() else listOf(Related("Animes relacionados", related))
    }

    /**
     * The anime page loads its file table from a JSON fragment. Each row has the
     * display name, format, type ("Video", "Audio"…), size and a direct download link;
     * only playable videos are kept.
     *
     * episode.url is the absolute download URL on the file host, so playback needs
     * no extra request.
     */
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val fragmentUrl = "$baseUrl/pages-anime.php".toHttpUrl().newBuilder()
            .addQueryParameter("id", anime.url)
            .addQueryParameter("fragmento", "episodios")
            .build()
        val fragment = client.get(fragmentUrl).parseAs<FragmentDto>().html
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

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val fileName = episode.url.fileName()
        // Release tag in the file name, e.g. "[BDRip 1080p HEVC-10bits FLAC]".
        val release = RELEASE_TAG_REGEX.findAll(fileName).lastOrNull()?.groupValues?.get(1)
        val resolution = release?.let { RESOLUTION_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }

        val video = Video(
            videoUrl = episode.url,
            videoTitle = release ?: fileName.substringAfterLast(".").uppercase(),
            resolution = resolution,
            headers = headers,
            preferred = true,
            initialized = true,
        )
        return listOf(video).toHosterList()
    }

    /**
     * Card images are 16:9 episode stills; the poster art follows the site's
     * slug convention at /img/img-anime/<slug>/<slug>-port.jpg.
     */
    private fun posterUrl(animeUrl: String): String {
        val slug = animeUrl.substringAfterLast('/').removeSuffix(".html")
        return "$baseUrl/img/img-anime/$slug/$slug-port.jpg"
    }

    private fun String.fileName(): String = URLDecoder.decode(substringAfterLast("/"), "UTF-8")

    /** Lowercases and strips accents: the site writes "En Emisión" and "En Emision". */
    private fun String.normalizeAccents(): String {
        val nfd = Normalizer.normalize(this.lowercase().trim(), Normalizer.Form.NFD)
        return nfd.replace(ACCENTS_REGEX, "")
    }

    companion object {
        private val ANIME_SECTIONS = setOf("bd", "web", "ova-peliculas")

        private val PLAYABLE_FORMATS = setOf("mp4", "mkv")

        // Episode number extraction — tried in order of specificity.

        /** Matches SxxExx patterns, e.g. "S01E22" → captures "22". */
        private val EPISODE_SXX_EXX_REGEX = Regex("""[Ss]\d+[Ee](\d+)""")

        /** Matches bare Exx patterns, e.g. "E01" → captures "1". */
        private val EPISODE_EXX_REGEX = Regex("""(?<![Ss]\d{1,4})[Ee](\d+)""")

        /** Matches a trailing integer in the name, e.g. "Episode 5" → captures "5". */
        private val EPISODE_TRAILING_INT_REGEX = Regex("""(\d+)\s*$""")

        private val RELEASE_TAG_REGEX = Regex("""\[([^\]]*\d{3,4}p[^\]]*)\]""", RegexOption.IGNORE_CASE)

        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)

        /**
         * Detects extras by name (vocabulary observed on the site: "OVA",
         * "(OVA)", "Especial(es)", "Película/Pelicula", "NCOP/NCOPV", "NCED"),
         * so they can be grouped after the regular episodes.
         */
        private val SPECIAL_REGEX = Regex(
            """\b(?:oad|ova|especiales|especial|peliculas?|películas?|ncopv|ncop|nced)\b""",
            RegexOption.IGNORE_CASE,
        )

        private val ACCENTS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    }
}

@Serializable
private class FragmentDto(val html: String)
