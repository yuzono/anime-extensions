package eu.kanade.tachiyomi.animeextension.de.animestream

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeStream : AniSource() {

    override val supportsLatest = true

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing(page, isMovie = false, genre = null)

    private suspend fun listing(page: Int, isMovie: Boolean, genre: String?): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (genre == null) {
                addPathSegment(if (isMovie) "alle-filme" else "alle-serien")
            } else {
                addPathSegment(if (isMovie) "filme-genre" else "serien-genre")
                addQueryParameter("genre", genre)
                addQueryParameter("type", "main")
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url).asJsoup()
        val animes = document.select("div.grid-layout div.panel").map(::animeFromPanel)
        return AnimesPage(animes, document.hasNextPage())
    }

    private fun animeFromPanel(element: Element) = SAnime.create().apply {
        val link = element.selectFirst("a.panel-link")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.ownText()
        thumbnail_url = element.selectFirst("a.content-box img")?.absUrl("src")
    }

    private fun Document.hasNextPage(): Boolean {
        val (current, last) = selectFirst("div.pagination .page-info")?.text()
            ?.split("/")?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.size == 2 } ?: return false
        return current < last
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(baseUrl).asJsoup()
        val animes = document.select("div.grid-layout div.panel").map(::animeFromPanel)
        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) {
            return listing(page, filters.firstInstance<TypeFilter>().isMovie, filters.firstInstance<GenreFilter>().genre)
        }

        query.toHttpUrlOrNull()?.takeIf { it.host == baseUrl.toHttpUrl().host }?.let { url ->
            val path = entryPath(url) ?: throw Exception("Nicht unterstützter Link")
            val anime = fetchDetails(SAnime.create().apply { this.url = path })
            return AnimesPage(listOf(anime), false)
        }

        if (page > 1) return AnimesPage(emptyList(), false)

        val url = "$baseUrl/search.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .build()
        val document = client.get(url).asJsoup()
        val animes = document.select("div.search-result-item").map { element ->
            SAnime.create().apply {
                val link = element.selectFirst("div.result-content h3 a")!!
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text()
                thumbnail_url = element.selectFirst("div.result-image img")?.absUrl("src")
            }
        }
        return AnimesPage(animes, false)
    }

    private fun entryPath(url: HttpUrl): String? {
        val segments = url.pathSegments.filter(String::isNotEmpty)
        return segments.takeIf { it.size == 2 && it[0] in ENTRY_PATHS }
            ?.joinToString("/", prefix = "/")
    }

    override fun getFilterList() = getFilters()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = if (fetchDetails || fetchEpisodes) fetchDocument(anime) else null
        return SAnimeUpdate(
            anime = if (fetchDetails) document!!.toSAnime(anime.url) else anime,
            episodes = if (fetchEpisodes) document!!.toEpisodes(anime.url) else episodes,
        )
    }

    private suspend fun fetchDocument(anime: SAnime): Document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).asJsoup()

    private suspend fun fetchDetails(anime: SAnime): SAnime = fetchDocument(anime).toSAnime(anime.url)

    private fun Document.toSAnime(path: String) = SAnime.create().apply {
        url = path
        val header = selectFirst("div.series-header")!!
        val heading = header.selectFirst("div.series-info h1")!!
        title = heading.ownText()
        thumbnail_url = header.selectFirst("div.series-cover img")?.absUrl("src")
        genre = header.select("div.genres a").joinToString { it.text() }
            .takeIf(String::isNotEmpty)
        val isMovie = path.isMoviePath()
        status = if (isMovie) {
            SAnime.COMPLETED
        } else {
            when (header.selectFirst("div.series-meta .status")?.text()?.lowercase()) {
                "completed" -> SAnime.COMPLETED
                "ongoing" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
        if (isMovie) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            val text = header.selectFirst("#full-description")?.text()
                ?.takeIf(String::isNotEmpty)
                ?: header.selectFirst("#short-description")?.text()
            if (!text.isNullOrEmpty()) append(text)
            val meta = listOfNotNull(
                heading.selectFirst(".japanese-title")?.text()?.removeSurrounding("(", ")")
                    ?.takeIf(String::isNotEmpty)?.let { "Originaltitel: $it" },
                header.selectFirst("div.series-meta .year")?.text()?.let { "Jahr: $it" },
                header.selectFirst("div.series-meta .episodes")?.text()?.let { "Folgen: $it" },
                header.selectFirst("div.series-meta .runtime")?.text()?.let { "Laufzeit: $it" },
            )
            if (meta.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(meta.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun Document.toEpisodes(path: String): List<SEpisode> {
        if (path.isMoviePath()) {
            return listOf(
                SEpisode.create().apply {
                    url = path
                    name = "Film"
                    episode_number = 1F
                    scanlator = selectFirst("div.movie-language-info")?.languages()
                },
            )
        }

        val seriesId = seriesId()
        val seasons = select("#seasonSelect option").mapNotNull { it.attr("value").toIntOrNull() }
        return seasons.parallelMap { season ->
            seasonPanels(seriesId, season).mapIndexed { index, panel ->
                panel.toEpisode(path, season, index, seasons.size > 1)
            }.reversed()
        }.reversed().flatten()
    }

    private fun Document.seriesId(): String = SERIES_ID_REGEX.find(html())?.groupValues?.get(1)
        ?: throw Exception("Serien-ID nicht gefunden")

    /** The season's episode panels, oldest first. */
    private suspend fun seasonPanels(seriesId: String, season: Int): List<Element> {
        val tokenUrl = "$baseUrl/generate_token.php".toHttpUrl().newBuilder()
            .addQueryParameter("serie_id", seriesId)
            .addQueryParameter("season", season.toString())
            .build()
        val tokenDto = client.get(tokenUrl, CacheControl.FORCE_NETWORK).parseAs<TokenDto>()
        val token = tokenDto.token ?: throw Exception(tokenDto.error ?: "Token konnte nicht erzeugt werden")
        val episodesUrl = "$baseUrl/includes/ajax/load_episodes.php".toHttpUrl().newBuilder()
            .addQueryParameter("serie_id", seriesId)
            .addQueryParameter("season", season.toString())
            .addQueryParameter("token", token)
            .build()
        val html = client.get(episodesUrl, CacheControl.FORCE_NETWORK).parseAs<EpisodesDto>().html
        return Jsoup.parseBodyFragment(html, baseUrl).select("div.episode-panel").reversed()
    }

    private fun Element.toEpisode(path: String, season: Int, index: Int, multiSeason: Boolean) = SEpisode.create().apply {
        url = "$path#$season-$index"
        val label = selectFirst(".episode-number")!!.text()
        val title = selectFirst(".episode-info h3")?.text()?.takeIf(String::isNotEmpty)
        val number = label.substringAfter("Episode ").toFloatOrNull()
        name = buildString {
            if (multiSeason) append("Staffel $season ")
            append(label)
            if (title != null) append(": $title")
        }
        episode_number = number ?: (index + 1).toFloat()
        scanlator = selectFirst(".episode-language-info")?.languages()
    }

    private fun Element.languages(): String? {
        val audio = selectFirst(".audio-info")?.flags().orEmpty()
        val subs = selectFirst(".subtitle-info")?.flags().orEmpty()
        return listOfNotNull(
            audio.takeIf(String::isNotEmpty)?.let { "Ton: $it" },
            subs.takeIf(String::isNotEmpty)?.let { "Untertitel: $it" },
        ).joinToString(" · ").takeIf(String::isNotEmpty)
    }

    private fun Element.flags(): String = select("svg.flag-icon").mapNotNull { flag ->
        val html = flag.html()
        FLAGS.entries.firstOrNull { html.contains(it.key, ignoreCase = true) }?.value
    }.distinct().joinToString(", ")

    // ============================ Video Links =============================

    // Every episode link opens the site's own Turnstile check, required again for each episode,
    // and leads to Eclipo, which decrypts the video in the browser.
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = throw Exception(
        "Wiedergabe nicht möglich: Anime-Stream verlangt vor jeder Folge eine Verifizierung und nutzt einen verschlüsselten Player.",
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = throw UnsupportedOperationException()

    // ============================= Utilities ==============================

    private fun String.isMoviePath() = startsWith("/anime-filme/")

    companion object {
        private val ENTRY_PATHS = setOf("anime-serien", "anime-filme")
        private val SERIES_ID_REGEX = Regex("""const\s+seriesId\s*=\s*(\d+)""")
        private val FLAGS = mapOf(
            "#ffce00" to "Deutsch",
            "#d30000" to "Japanisch",
        )
    }
}
