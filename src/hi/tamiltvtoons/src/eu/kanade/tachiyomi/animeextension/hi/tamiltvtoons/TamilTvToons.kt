package eu.kanade.tachiyomi.animeextension.hi.tamiltvtoons

import aniyomi.lib.gdflixextractor.GdFlixExtractor
import aniyomi.lib.hubcloudextractor.HubCloudExtractor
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Each post is a movie or one season of a show. Its "Watch / Download" page lists the files,
 * per episode for shows, which are played from their GDFlix or HubCloud pages.
 */
@Source
abstract class TamilTvToons : AniSource() {

    override val supportsLatest = true

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("$baseUrl/tv-show/page/$page/")

    // Search with no text lists every post, newest first
    override suspend fun getLatestUpdates(page: Int) = listing(searchUrl(page, ""))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val type = url.pathSegments.firstOrNull()
            if (url.host != baseUrl.toHttpUrl().host || type !in listOf("movie", "tv-show")) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/$type/${url.pathSegments[1]}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        if (query.isNotBlank()) return listing(searchUrl(page, query.trim()))
        val type = TYPES[filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0].second
        return listing("$baseUrl/$type/page/$page/")
    }

    private fun searchUrl(page: Int, query: String) = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment("page")
        .addPathSegment(page.toString())
        .addPathSegment("")
        .addQueryParameter("s", query)
        .build()
        .toString()

    private suspend fun listing(url: String): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("a.search-card[href]").mapNotNull { card ->
            val image = card.selectFirst("img")
            SAnime.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = (card.selectFirst(".search-card-title")?.text() ?: image?.attr("title")).orEmpty()
                    .let(::cleanTitle).ifEmpty { return@mapNotNull null }
                thumbnail_url = image?.absUrl("src")
            }
        }
        return AnimesPage(animes, document.selectFirst("a.next[href]") != null)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("The type only applies without search text"),
        TypeFilter(),
    )

    private class TypeFilter : AnimeFilter.Select<String>("Type", TYPES.map { it.first }.toTypedArray())

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val fullTitle = document.selectFirst("h1.vos-hero-title")!!.text()
        title = cleanTitle(fullTitle)
        thumbnail_url = document.selectFirst(".vos-hero-poster img")?.absUrl("src")
        description = buildString {
            document.selectFirst("#vosDesc")?.text()?.let { append(it) }
            if (fullTitle != title) append("\n\nRelease: $fullTitle")
        }.trim().ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val linksUrl = linksPageUrl(document) ?: return emptyList()
        if (anime.url.startsWith("/movie/")) {
            return listOf(
                SEpisode.create().apply {
                    url = linksUrl
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        return client.get(linksUrl).useAsJsoup().select("div.tv-item-card[data-type=ep]").mapIndexedNotNull { index, card ->
            val name = card.selectFirst(".tv-card-name")?.text() ?: return@mapIndexedNotNull null
            SEpisode.create().apply {
                url = "$linksUrl#$index"
                this.name = name
                episode_number = NUMBER_REGEX.find(name)?.value?.toFloatOrNull() ?: (index + 1).toFloat()
            }
        }.reversed()
    }

    private fun linksPageUrl(document: Document): String? = document.select("a.plasma-btn[href], a[href]:contains(Watch / Download)")
        .firstOrNull()?.absUrl("href")?.ifEmpty { null }

    override fun getEpisodeUrl(episode: SEpisode) = episode.url.substringBefore('#')

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(episode.url.substringBefore('#')).useAsJsoup()
        val buttons = when (val index = episode.url.substringAfter('#', "").toIntOrNull()) {
            null -> document.select("button[data-url]")
            else -> document.select("div.tv-item-card[data-type=ep]").getOrNull(index)?.select("button[data-url]").orEmpty()
        }
        return buttons.mapNotNull { button ->
            val url = button.absUrl("data-url").ifEmpty { return@mapNotNull null }
            if (!GdFlixExtractor.isGdFlixUrl(url) && !HubCloudExtractor.isHubCloudUrl(url)) return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = buttonLabel(button), internalData = url)
        }.distinctBy { it.internalData }
            .sortedByDescending { QUALITY_REGEX.find(it.hosterName)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
    }

    private fun buttonLabel(button: Element): String {
        val quality = button.classNames().firstOrNull { it.startsWith("q-") }?.removePrefix("q-")
        val text = button.selectFirst("strong")?.text().orEmpty().removePrefix("DOWNLOAD").trim()
        val specs = button.previousElementSibling()?.takeIf { it.hasClass("ddm-specs-row") }?.text()
        return listOfNotNull(specs ?: quality, text.ifEmpty { null }).joinToString(" - ").ifEmpty { "Download" }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val prefix = "${hoster.hosterName} - "
        return when {
            GdFlixExtractor.isGdFlixUrl(url) -> gdFlixExtractor.videosFromUrl(url, prefix)
            else -> hubCloudExtractor.videosFromUrl(url, prefix)
        }
    }

    private val gdFlixExtractor by lazy { GdFlixExtractor(client, headers) }
    private val hubCloudExtractor by lazy { HubCloudExtractor(client, headers) }

    // Titles carry the release details, as "Name (2004) 480p + 720p WEB-DL [Tamil] ..."
    private fun cleanTitle(title: String): String = RELEASE_REGEX.find(title)?.let { title.substring(0, it.range.first) }?.trim()
        ?.ifEmpty { null } ?: title

    companion object {
        private val TYPES = listOf("Shows" to "tv-show", "Movies" to "movie")
        private val NUMBER_REGEX = Regex("""\d+""")
        private val QUALITY_REGEX = Regex("""(?i)(\d{3,4})p""")
        private val RELEASE_REGEX = Regex("""(?i)\s(?:\d{3,4}p|4K|S\d{2}\b|WEB-?DL|HDRip|BluRay)""")
    }
}
