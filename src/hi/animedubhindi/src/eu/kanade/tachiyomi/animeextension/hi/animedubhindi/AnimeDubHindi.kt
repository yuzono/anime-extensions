package eu.kanade.tachiyomi.animeextension.hi.animedubhindi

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
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor

/**
 * Each post is a movie or one season. Its download page (on a separate links site) lists the
 * HubCloud and GDFlix files of every episode and quality, which are played directly.
 */
@Source
abstract class AnimeDubHindi : AniSource() {

    override val supportsLatest = false

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("$baseUrl/page/$page/")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull().isNullOrEmpty()) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${url.pathSegments.first()}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        if (query.isNotBlank()) {
            val searchUrl = "$baseUrl/page/$page/".toHttpUrl().newBuilder().addQueryParameter("s", query.trim()).build()
            return listing(searchUrl.toString())
        }
        val category = TYPES[filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0].second
        return listing(if (category.isEmpty()) "$baseUrl/page/$page/" else "$baseUrl/category/$category/page/$page/")
    }

    private suspend fun listing(url: String): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("article.post").mapNotNull { article ->
            val link = article.selectFirst("h2.entry-title a[href]") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = cleanTitle(link.text()).ifEmpty { return@mapNotNull null }
                thumbnail_url = article.selectFirst("img")?.absUrl("src")
            }
        }
        return AnimesPage(animes, document.selectFirst("a.next.page-numbers") != null)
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
        title = cleanTitle(document.selectFirst("h1.entry-title")!!.text())
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        val content = document.selectFirst("div.entry-content")
        description = content?.selectFirst("p:contains(Synopsis)")?.text()?.substringAfter(':')?.trim()?.ifEmpty { null }
        genre = content?.selectFirst("p:contains(Genres:), li:contains(Genres:)")?.text()
            ?.substringAfter("Genres:")?.substringBefore("Quality")?.split('|')?.map(String::trim)?.filter(String::isNotEmpty)
            ?.joinToString()?.ifEmpty { null }
        status = when {
            document.select("a[rel=category tag]").any { it.text().equals("Ongoing", true) } -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    // A post can have one download page per season, each numbering its episodes from 1
    private suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val pages = downloadPages(document)
        return pages.withIndex().toList()
            .parallelFlatMap { (index, page) -> downloadFiles(page).distinctBy { it.episode }.map { index to it } }
            .sortedWith(compareByDescending<Pair<Int, DownloadFile>> { it.first }.thenByDescending { it.second.episodeNumber })
            .map { (index, file) ->
                SEpisode.create().apply {
                    url = "${anime.url}#${pages[index].slug}/${file.episode}"
                    val episode = if (file.episode == MOVIE) "Movie" else "Episode ${file.episode}"
                    name = if (pages.size > 1) "${pages[index].label} - $episode" else episode
                    episode_number = file.episodeNumber
                }
            }
    }

    /** The post's download pages, with their labels, in post order. */
    private fun downloadPages(document: Document): List<DownloadPage> = document.select("div.entry-content a[href*=adhlinks]")
        .map { DownloadPage(it.absUrl("href"), it.text().removePrefix("Download").trim().ifEmpty { "Part" }) }
        .distinctBy { it.slug }

    private suspend fun downloadFiles(page: DownloadPage): List<DownloadFile> {
        val document = client.get(page.url).useAsJsoup()
        return filesFromPage(document.selectFirst("article, main") ?: document.body())
    }

    // Episode and quality labels come before their links, as headings or plain text
    private fun filesFromPage(root: Element): List<DownloadFile> {
        val files = mutableListOf<DownloadFile>()
        var episode = MOVIE
        var quality = ""
        root.traverse(
            NodeVisitor { node, _ ->
                when {
                    node is TextNode -> {
                        val text = node.text().trim()
                        EPISODE_REGEX.find(text)?.let { episode = it.groupValues[1] }
                        QUALITY_REGEX.find(text)?.let { quality = it.value.trim() }
                        SIZE_REGEX.find(text)?.let { if (it.value !in quality) quality = "$quality ${it.value}".trim() }
                    }
                    node is Element && node.tagName() == "a" -> {
                        val href = node.absUrl("href")
                        if (GdFlixExtractor.isGdFlixUrl(href) || HubCloudExtractor.isHubCloudUrl(href)) {
                            files += DownloadFile(episode, quality, href)
                        }
                    }
                }
            },
        )
        return files
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (slug, number) = episode.url.substringAfter('#').split('/', limit = 2)
        val document = client.get(baseUrl + episode.url.substringBefore('#')).useAsJsoup()
        // Only the episode's own download page is read, so another broken page can't fail it
        val page = downloadPages(document).firstOrNull { it.slug == slug } ?: return emptyList()
        return downloadFiles(page).filter { it.episode == number }.map { file ->
            val server = if (GdFlixExtractor.isGdFlixUrl(file.url)) "GDFlix" else "HubCloud"
            Hoster(hosterUrl = file.url, hosterName = "${file.quality} - $server".removePrefix(" - "), internalData = file.url)
        }.distinctBy { it.internalData }
            .sortedByDescending { QUALITY_NUMBER_REGEX.find(it.hosterName)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val prefix = "${hoster.hosterName} - "
        return when {
            GdFlixExtractor.isGdFlixUrl(url) -> gdFlixExtractor.videosFromUrl(url, prefix)
            else -> hubCloudExtractor.videosFromUrl(url, prefix)
        }
    }

    override fun getEpisodeUrl(episode: SEpisode) = baseUrl + episode.url.substringBefore('#')

    private val gdFlixExtractor by lazy { GdFlixExtractor(client, headers) }
    private val hubCloudExtractor by lazy { HubCloudExtractor(client, headers) }

    // Titles end with the release details, as "Name Season 19 Hindi, Tamil (Multi Audio) BluRay Episodes Download"
    private fun cleanTitle(title: String): String = title.replace(TITLE_SUFFIX_REGEX, "").trim().ifEmpty { title }

    private class DownloadPage(val url: String, val label: String) {
        // Identifies the page in episode urls, as its position changes when the post is edited
        val slug = url.trimEnd('/').substringAfterLast('/')
    }

    private class DownloadFile(val episode: String, val quality: String, val url: String) {
        val episodeNumber get() = episode.toFloatOrNull() ?: 1F
    }

    companion object {
        private const val MOVIE = "movie"
        private val TYPES = listOf("All" to "", "Series" to "series", "Movies" to "movie")
        private val EPISODE_REGEX = Regex("""(?i)\bEpisode\s*:?\s*(\d+)""")
        private val QUALITY_REGEX = Regex("""(?i)\d{3,4}P(?:\s+x26[45])?(?:\s+10bit)?(?:\s+HQ)?""")
        private val SIZE_REGEX = Regex("""(?i)\d+(?:\.\d+)?\s*[GM]B""")
        private val QUALITY_NUMBER_REGEX = Regex("""(?i)(\d{3,4})P""")
        private val TITLE_SUFFIX_REGEX = Regex("""(?i)\s+(?:Hindi|Tamil|Telugu|English|Japanese)\b.*$""")
    }
}
