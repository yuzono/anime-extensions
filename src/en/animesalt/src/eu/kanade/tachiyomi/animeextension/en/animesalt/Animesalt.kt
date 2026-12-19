package eu.kanade.tachiyomi.animeextension.en.animesalt

import androidx.preference.PreferenceScreen
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animeextension.en.animesalt.extractors.AbyssExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Animesalt :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4) { it.host == baseUrl.toHttpUrl().host }

    private val siteHeaders: Headers
        get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun getPopularAnime(page: Int): AnimesPage = getAnimesPage(listingUrl("type/popular", page))

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getAnimesPage(listingUrl("tv", page))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = listingUrl("", page).newBuilder().addQueryParameter("s", query.trim()).build()
            return getAnimesPage(url)
        }

        val params = filters.filterIsInstance<QueryFilter>().filter { it.value.isNotEmpty() }
        if (params.isEmpty()) return getPopularAnime(page)

        val url = listingUrl("tv", page).newBuilder().apply {
            params.forEach { addQueryParameter(it.key, it.value) }
        }.build()
        return getAnimesPage(url)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    // WordPress paginates archives as /<path>/page/<n>/
    private fun listingUrl(path: String, page: Int): HttpUrl {
        val pagePath = if (page > 1) "page/$page/" else ""
        val prefix = if (path.isEmpty()) "" else "$path/"
        return "$baseUrl/$prefix$pagePath".toHttpUrl()
    }

    private suspend fun getAnimesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url, siteHeaders).asJsoup()
        val animes = document.select(ANIME_SELECTOR).mapNotNull { it.toSAnime() }.distinctBy { it.url }
        val loadMore = document.selectFirst("#load-more-btn")
        val hasNextPage = if (loadMore != null) {
            val current = loadMore.attr("data-page").toIntOrNull() ?: 1
            val max = loadMore.attr("data-max").toIntOrNull() ?: 1
            current < max
        } else {
            document.selectFirst("a.next.page-numbers") != null
        }
        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst("a.card-link, .entry-title a") ?: return null
        val href = link.absUrl("href").takeIf { it.isNotEmpty() } ?: return null
        val name = selectFirst(".card-details h3, .entry-title")?.text()?.takeIf { it.isNotEmpty() }
            ?: link.text().takeIf { it.isNotEmpty() }
            ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            title = name
            thumbnail_url = selectFirst(".poster-wrap img, img")?.imageUrl()
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}", siteHeaders).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime.url) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.hero-title-main, h1")?.text()?.takeIf { it.isNotEmpty() } ?: anime.title
        thumbnail_url = document.selectFirst(".hero-poster-mini")?.imageUrl() ?: anime.thumbnail_url
        description = document.selectFirst(".synopsis-text")?.text()?.takeIf { it.isNotEmpty() }
        genre = document.select("a.tax-badge[href*=/genre/]").joinToString { it.text() }.takeIf { it.isNotEmpty() }
        status = parseStatus(document.select(".quick-meta-bar span").joinToString(" ") { it.text() })
        initialized = true
    }

    private fun parseStatus(meta: String): Int {
        val text = meta.lowercase()
        val words = WORD_REGEX.findAll(text).map { it.value }.toSet()
        return when {
            "not yet" in text || "unreleased" in words || "upcoming" in words -> SAnime.UNKNOWN
            "ongoing" in words || "releasing" in words || "returning" in words -> SAnime.ONGOING
            "completed" in words || "finished" in words || "ended" in words || "released" in words -> SAnime.COMPLETED
            "canceled" in words || "cancelled" in words -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
    }

    private fun parseEpisodes(document: Document, animeUrl: String): List<SEpisode> {
        val path = animeUrl.substringBefore('#')
        return document.episodeTiles().mapIndexed { index, tile ->
            SEpisode.create().apply {
                // The servers change over time, so only the tile's slug identifies the episode
                url = "$path#${tile.slug}"
                name = tile.name
                episode_number = NUMBER_REGEX.find(tile.name)?.value?.toFloatOrNull()
                    ?: NUMBER_REGEX.find(tile.slug)?.value?.toFloatOrNull()
                    ?: (index + 1).toFloat()
            }
        }.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val slug = episode.url.substringAfter('#', "")
        val document = client.get("$baseUrl${episode.url.substringBefore('#')}", siteHeaders).asJsoup()
        val tile = document.episodeTiles().firstOrNull { it.slug == slug } ?: return emptyList()
        return tile.servers
            .distinctBy { it.url }
            .mapIndexed { index, server -> server.toHoster(index) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val host = url.toHttpUrlOrNull()?.host ?: return emptyList()
        return when {
            AbyssExtractor.isAbyssHost(host) -> abyssExtractor.videosFromUrl(url)
            "vidmoly" in host -> vidMolyExtractor.videosFromUrl(url)
            else -> universalExtractor.videosFromUrl(url, siteHeaders)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    // Each tile calls triggerEpisode(servers, name, slug, this)
    private fun Document.episodeTiles(): List<EpisodeTile> = select(".ep-tile[data-slug]").mapNotNull { tile ->
        val match = TRIGGER_REGEX.find(tile.attr("onclick")) ?: return@mapNotNull null
        // A malformed tile is skipped so the other episodes still load
        runCatching {
            EpisodeTile(
                slug = tile.attr("data-slug"),
                name = match.groupValues[2].parseAs<String>().ifEmpty { tile.text() },
                servers = match.groupValues[1].parseAs<List<ServerDto>>(),
            )
        }.getOrNull()
    }

    private fun Element.imageUrl(): String? = sequenceOf("src", "data-src", "data-lazy-src")
        .map { absUrl(it) }
        .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }

    companion object {
        private const val ANIME_SELECTOR = "article.anime-card, article.type-tv, article.type-movies"
        private val TRIGGER_REGEX = Regex("""triggerEpisode\((\[.*\])\s*,\s*("(?:[^"\\]|\\.)*")\s*,\s*"(?:[^"\\]|\\.)*"\s*,\s*this\)""")
        private val WORD_REGEX = Regex("""[a-z]+""")
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
