package eu.kanade.tachiyomi.animeextension.hi.multimovies

import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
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
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class Multimovies : AniSource() {

    override val supportsLatest = true

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = catalog(listOf("sort" to "views"), page)

    override suspend fun getLatestUpdates(page: Int) = catalog(listOf("sort" to "latest"), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val segments = url.pathSegments
            if (segments.size < 2 || segments[0] !in listOf("movie", "series")) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${segments[0]}/${segments[1]}" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        // Search results continue on the catalog, which takes the query too
        if (query.isNotBlank()) return catalog(listOf("q" to query.trim(), "sort" to "latest"), page)
        val params = filters.filterIsInstance<QueryFilter>().filter { it.value.isNotEmpty() }.map { it.key to it.value }
        return catalog(params.ifEmpty { listOf("sort" to "latest") }, page)
    }

    private suspend fun catalog(params: List<Pair<String, String>>, page: Int): AnimesPage {
        val url = "$baseUrl/catalog".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return client.get(url).useAsJsoup().toAnimesPage()
    }

    // Each card carries its title, path and poster as json
    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select("article.poster-card [data-save-title]").mapNotNull { element ->
            val card = runCatching { element.attr("data-save-title").parseAs<CardDto>() }.getOrNull() ?: return@mapNotNull null
            SAnime.create().apply {
                url = card.url
                title = card.title
                thumbnail_url = card.poster
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, selectFirst("a[rel=next]") != null)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the filters"),
        GenreFilter(),
        TypeFilter(),
        ProviderFilter(),
        YearFilter(),
        SortFilter(),
    )

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) episodeList(anime, document) else episodes,
        )
    }

    private fun Document.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = selectFirst("h1")?.text()?.ifEmpty { null } ?: anime.title
        thumbnail_url = anime.thumbnail_url ?: selectFirst("meta[property=og:image]")?.attr("content")
        genre = selectFirst(".cinejoy-detail-genres")?.text()?.split("•")?.joinToString { it.trim() }?.ifEmpty { null }
        description = buildString {
            selectFirst("#cinejoyOverview")?.text()?.let { append(it) }
            val pills = select(".cinejoy-meta-pill").map { it.text() }.filter { it.isNotEmpty() }
            if (pills.isNotEmpty()) append("\n\n").append(pills.joinToString(" · "))
        }.trim().ifEmpty { null }
        status = if (anime.url.startsWith("/movie/")) SAnime.COMPLETED else SAnime.UNKNOWN
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeList(anime: SAnime, document: Document): List<SEpisode> {
        if (!anime.url.startsWith("/series/")) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }
        val seasons = document.select("select.cinejoy-season-select:not(.episode-range-select) option").mapNotNull { it.attr("value").toIntOrNull() }
        val current = document.selectFirst("select.cinejoy-season-select:not(.episode-range-select) option[selected]")?.attr("value")?.toIntOrNull()
        val pages = seasons.ifEmpty { listOf(current ?: 1) }.parallelFlatMap { season ->
            val seasonPage = if (season == current || seasons.isEmpty()) document else client.get(seasonUrl(anime, season)).useAsJsoup()
            // Long seasons are split into ranges of episodes
            val ranges = seasonPage.select("select.episode-range-select option:not([selected])").map { it.attr("value") }.filter { it.isNotEmpty() }
            listOf(seasonPage) + ranges.parallelFlatMap { range ->
                listOf(client.get(seasonUrl(anime, season, range)).useAsJsoup())
            }
        }
        val multiSeason = seasons.size > 1
        return pages.flatMap { it.select(".cinejoy-ep-card") }.mapNotNull { card ->
            val (season, number) = EPISODE_ID_REGEX.find(card.id())?.destructured ?: return@mapNotNull null
            val link = card.selectFirst("a.cinejoy-ep-thumb-link") ?: return@mapNotNull null
            val title = card.selectFirst(".cinejoy-ep-name")?.text().orEmpty()
            SEpisode.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                episode_number = number.toFloat()
                name = buildString {
                    if (multiSeason) append("S$season ")
                    append("Episode $number")
                    if (title.isNotEmpty() && !title.equals("Episode $number", ignoreCase = true)) append(": $title")
                }
                preview_url = card.selectFirst("img")?.absUrl("src")?.ifEmpty { null }
                date_upload = season.toLong()
            }
        }.distinctBy { it.url }
            // The season sorts first; it is kept in date_upload only until here
            .sortedWith(compareByDescending<SEpisode> { it.date_upload }.thenByDescending { it.episode_number })
            .onEach { it.date_upload = 0L }
    }

    private fun seasonUrl(anime: SAnime, season: Int, range: String? = null) = (baseUrl + anime.url).toHttpUrl().newBuilder()
        .addQueryParameter("season", season.toString())
        .apply { if (range != null) addQueryParameter("ep_range", range) }
        .build()

    // ============================ Video Links =============================

    /**
     * Only the Cineverse server is used: it lists plain mirrors, some with Hindi audio. The
     * others resolve through TMDB-keyed apis, some behind a proof-of-work check.
     */
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val html = client.get(baseUrl + episode.url).bodyString()
        val config = WATCH_CONFIG_REGEX.find(html)?.groupValues?.get(1)?.parseAs<WatchConfigDto>() ?: return emptyList()
        return config.initialServers
            .filter { it.url.toHttpUrlOrNull()?.host?.endsWith(CINEVERSE_DOMAIN) == true }
            .parallelCatchingFlatMap { server -> cineverseMirrors(server.url) }
            .distinctBy { it.internalData }
    }

    private suspend fun cineverseMirrors(embedUrl: String): List<Hoster> {
        val embed = embedUrl.toHttpUrl()
        val hub = "${embed.scheme}://${embed.host}"
        val document = client.get(embedUrl).useAsJsoup()
        return document.select(".srv-item[data-platform][data-code]").mapNotNull { item ->
            val platform = item.attr("data-platform")
            if (platform !in SUPPORTED_PLATFORMS) return@mapNotNull null
            val mirror = MirrorDto(hub, platform, item.attr("data-code"), item.attr("data-url"))
            Hoster(hosterUrl = embedUrl, hosterName = item.attr("data-pname").ifEmpty { platform }, internalData = mirror.toJsonString())
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val mirror = hoster.internalData.parseAs<MirrorDto>()
        val prefix = "${hoster.hosterName} - "
        return when (mirror.platform) {
            "filemoon" -> filemoonExtractor.videosFromUrl("https://$BYSE_HOST/e/${mirror.code}", prefix, refererHeaders, "${mirror.hub}/")
            "streamhg" -> streamWishExtractor.videosFromUrl(mirror.url, hoster.hosterName)
            "earnvids" -> vidHideExtractor.videosFromUrl(mirror.url) { "$prefix$it" }
            else -> proxyStream(mirror, prefix)
        }
    }

    /** The hub's proxy page names the stream in a `src` variable. */
    private suspend fun proxyStream(mirror: MirrorDto, prefix: String): List<Video> {
        val url = "${mirror.hub}/proxy.php".toHttpUrl().newBuilder()
            .addQueryParameter("p", mirror.platform)
            .addQueryParameter("c", mirror.code)
            .addQueryParameter("title", "")
            .addQueryParameter("site_ref", "$baseUrl/")
            .addQueryParameter("noredirect", "1")
            .build()
        val hubHeaders = headers.newBuilder().set("Referer", "${mirror.hub}/").build()
        val html = client.get(url, hubHeaders).bodyString()
        val stream = PROXY_SRC_REGEX.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
            ?.let { mirror.hub.toHttpUrl().resolve(it)?.toString() }
            ?: return emptyList()
        return playlistUtils.extractFromHls(
            playlistUrl = stream,
            referer = "${mirror.hub}/",
            masterHeaders = hubHeaders,
            videoHeaders = hubHeaders,
            videoNameGen = { "$prefix$it" },
        )
    }

    // Built at use, so a changed base url applies at once
    private val refererHeaders get() = headers.newBuilder().set("Referer", "$baseUrl/").build()
    private val playlistUtils get() = PlaylistUtils(client, refererHeaders)
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamWishExtractor get() = StreamWishExtractor(client, refererHeaders)
    private val vidHideExtractor get() = VidHideExtractor(client, refererHeaders)

    companion object {
        private const val CINEVERSE_DOMAIN = "modiplay.xyz"
        private const val BYSE_HOST = "bysetayico.com"
        private val SUPPORTED_PLATFORMS = setOf("vsembed", "filemoon", "streamhg", "earnvids")

        private val EPISODE_ID_REGEX = Regex("""ep-item-(\d+)-(\d+)""")
        private val WATCH_CONFIG_REGEX = Regex("""const watchConfig = (\{.*?\});\s*\n""")
        private val PROXY_SRC_REGEX = Regex("""var\s+src\s*=\s*"([^"]+)"""")
    }
}
