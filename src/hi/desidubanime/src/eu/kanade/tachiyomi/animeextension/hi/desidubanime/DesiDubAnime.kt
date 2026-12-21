package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** Behind Cloudflare, which the app clears in its WebView. Same site theme as DoraBash. */
@Source
abstract class DesiDubAnime : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("anime", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val segments = url.pathSegments
            if (url.host != baseUrl.toHttpUrl().host || segments.size < 2 || segments[0] !in listOf("anime", "watch")) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${segments[0]}/${segments[1]}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        if (query.isNotBlank()) return search(query.trim())

        val path = filters.filterIsInstance<PathFilter>().firstOrNull { it.path.isNotEmpty() }?.path ?: "anime"
        return listing(path, page)
    }

    private suspend fun listing(path: String, page: Int): AnimesPage {
        val response = client.get("$baseUrl/$path/page/$page/", ensureSuccess = false)
        // Past the last page the site answers 404
        if (response.code == 404) return response.close().let { AnimesPage(emptyList(), false) }
        val animes = response.useAsJsoup().select("article.anime-card").mapNotNull { card ->
            // Prefer the series link, which stays the same as new episodes come out
            val link = card.selectFirst("a[href*=/anime/]") ?: card.selectFirst("a[href*=/watch/]") ?: return@mapNotNull null
            val image = card.selectFirst("img")
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.attr("title").ifEmpty { image?.attr("alt")?.removeSuffix(" poster").orEmpty() }
                    .ifEmpty { return@mapNotNull null }
                thumbnail_url = image?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
            }
        }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    // The site's own search box uses this api, which answers with an html fragment
    private suspend fun search(query: String): AnimesPage {
        val url = "$baseUrl/wp-json/kiranime/v1/anime/search".toHttpUrl().newBuilder().addQueryParameter("query", query).build()
        val html = client.get(url).parseAs<SearchResponse>().result.orEmpty()
        val animes = Jsoup.parseBodyFragment(html, baseUrl).select("a[href*=/anime/]").mapNotNull { link ->
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.selectFirst("p.font-semibold, p.text-sm")?.text()?.ifEmpty { null }
                    ?: link.text().substringBefore("|").trim().ifEmpty { return@mapNotNull null }
                thumbnail_url = link.selectFirst("img")?.let { it.absUrl("src").ifEmpty { it.absUrl("data-src") } }
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Filters apply without search text; the first one set is used"),
        LanguageFilter(),
        GenreFilter(),
        SeasonFilter(),
    )

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val (seriesUrl, document) = seriesPage(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, seriesUrl ?: anime.url) else episodes,
        )
    }

    /** Cards link to the newest episode: its page names the series. */
    private suspend fun seriesPage(anime: SAnime): Pair<String?, Document> {
        val page = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        if (!anime.url.startsWith("/watch/")) return anime.url to page
        val seriesUrl = page.selectFirst("div.anime-data h4 a[href], a[href*=/anime/][title]")?.absUrl("href")?.ifEmpty { null }
            ?: return null to page
        return seriesUrl to client.get(seriesUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val heading = document.selectFirst("h1")
        title = heading?.textNodes()?.map { it.text().trim() }?.firstOrNull { it.isNotEmpty() }
            ?: heading?.text()?.ifEmpty { null }
            ?: document.selectFirst("meta[property=og:title]")!!.attr("content").substringBeforeLast(" - ").trim()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        val info = document.select("dl > div").associate { it.selectFirst("dt")?.text().orEmpty() to it.selectFirst("dd")?.text().orEmpty() }
        description = buildString {
            document.selectFirst("section[aria-label*=Overview]")?.select("p")?.joinToString("\n\n") { it.text() }
                ?.let { append(it) }
            val extra = listOf("Native", "Type", "Episodes", "Aired").mapNotNull { key ->
                info[key]?.takeIf { it.isNotEmpty() && it != "N/A" }?.let { "$key: $it" }
            }
            if (extra.isNotEmpty()) append("\n\n").append(extra.joinToString("\n"))
        }.trim().ifEmpty { null }
        author = info["Studios"]?.takeIf { it.isNotEmpty() && it != "N/A" }
        genre = document.select("a[href*=/genre/]").joinToString { it.text() }.ifEmpty { null }
        status = when (info["Status"]?.lowercase()) {
            null -> SAnime.UNKNOWN
            "finished airing", "completed" -> SAnime.COMPLETED
            "currently airing", "ongoing", "airing" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(document: Document, pageUrl: String): List<SEpisode> {
        val seasons = document.select("button[data-season]").map { it.attr("data-season") to it.text() }
            .ifEmpty { listOfNotNull(document.selectFirst("#seasonContent")?.attr("data-season")?.let { it to "" }) }
            .filter { it.first.isNotEmpty() }
            .distinctBy { it.first }
        if (seasons.isEmpty()) {
            // A movie plays on its own watch page
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(baseUrl.toHttpUrl().resolve(pageUrl).toString())
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        val labelled = seasons.size > 1
        return seasons.withIndex().toList().parallelFlatMap { (index, season) ->
            seasonEpisodes(season.first).map { dto ->
                dto.toSEpisode(if (labelled) season.second.ifEmpty { "Season ${index + 1}" } else null, index)
            }
        }.distinctBy { it.url }
            .sortedWith(compareByDescending<SEpisode> { it.date_upload }.thenByDescending { it.episode_number })
            .onEach { it.date_upload = 0L }
    }

    private suspend fun seasonEpisodes(seasonId: String): List<EpisodeDto> {
        val episodes = mutableListOf<EpisodeDto>()
        for (page in 1..MAX_EPISODE_PAGES) {
            val url = "$baseUrl/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
                .addQueryParameter("action", "get_episodes")
                .addQueryParameter("anime_id", seasonId)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("order", "asc")
                .build()
            val batch = client.get(url).parseAs<EpisodesResponse>().data?.episodes.orEmpty()
            // A page past the end repeats earlier episodes or is empty
            val new = batch.filter { dto -> episodes.none { it.url == dto.url } }
            if (new.isEmpty()) break
            episodes += new
        }
        return episodes
    }

    // The season's position is kept in date_upload only to sort, and cleared after
    private fun EpisodeDto.toSEpisode(season: String?, seasonIndex: Int) = SEpisode.create().apply {
        setUrlWithoutDomain(this@toSEpisode.url)
        episode_number = metaNumber?.toFloatOrNull() ?: NUMBER_REGEX.find(number.orEmpty())?.value?.toFloatOrNull() ?: 0F
        name = listOfNotNull(season, number, title?.ifEmpty { null }).joinToString(" - ").ifEmpty { "Episode" }
        date_upload = seasonIndex.toLong()
    }

    // ============================ Video Links =============================

    // Servers carry their name and player url, each base64-encoded, as "name:url"
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK)
        .useAsJsoup()
        .select("div.player-selection span[data-embed-id]")
        .mapNotNull { span ->
            val (name, url) = span.attr("data-embed-id").split(':', limit = 2)
                .takeIf { it.size == 2 }
                ?.map { String(Base64.decode(it, Base64.DEFAULT)) }
                ?: return@mapNotNull null
            if (!isSupported(url)) return@mapNotNull null
            val audio = if (span.closest(".player-dub") != null) "Dub" else "Sub"
            Hoster(hosterUrl = url, hosterName = "${span.text().ifEmpty { name }} ($audio)", internalData = url)
        }

    private fun isSupported(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return AbyssExtractor.isAbyssHost(host) || "vidmoly" in host || FILEMOON_HOSTS.any { it in host }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val host = url.toHttpUrl().host
        val prefix = "${hoster.hosterName} - "
        return when {
            AbyssExtractor.isAbyssHost(host) -> abyssExtractor.videosFromUrl(url, prefix)
            "vidmoly" in host -> vidMolyExtractor.videosFromUrl(url, prefix)
            else -> filemoonExtractor.videosFromUrl(url, prefix, headers, "$baseUrl/")
        }
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }

    companion object {
        private const val MAX_EPISODE_PAGES = 50
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val FILEMOON_HOSTS = listOf("filemoon", "byse", "bysevepoin", "bysekoze", "bysetayico")
    }
}
