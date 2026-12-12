package eu.kanade.tachiyomi.animeextension.es.nartodrama

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.Locale

@Source
abstract class NartoDrama : AniSource() {

    override val supportsLatest = true

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)
        .addCookie(COOKIE_CHECK_NAME to cookieCheckValue)
        .addInterceptor(::requireBrowserCheck)

    // The site's check script only stores a random value to prove cookies work, then reloads; this is
    // the same value it would write.
    private val cookieCheckValue by lazy {
        System.currentTimeMillis().toString(36) + (1..8).map { "0123456789abcdefghijklmnopqrstuvwxyz".random() }.joinToString("")
    }

    // Kept for when the check changes: the page is then a short "Loading" stub instead of the real HTML.
    private fun requireBrowserCheck(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val isHtml = response.header("Content-Type")?.startsWith("text/html") == true
        if (isHtml && response.peekBody(BROWSER_CHECK_PEEK).string().contains("<title>Loading")) {
            response.close()
            throw IOException(intl["browser_check_required"])
        }
        return response
    }

    private fun siteUrl(path: String = "/") = "$baseUrl$path".toHttpUrl().newBuilder().addQueryParameter("lang", LANG)

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalog(siteUrl().addQueryParameter("sort", "popular"), page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = catalog(siteUrl(), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            return catalog(siteUrl("/search").addQueryParameter("q", query.trim()), page)
        }
        val provider = filters.firstInstance<ProviderFilter>().value
        val genre = filters.firstInstance<GenreFilter>().value
        val tag = filters.firstInstance<TagFilter>().value
        return when {
            provider.isNotEmpty() -> providerCatalog(provider, page)
            genre.isNotEmpty() -> catalog(siteUrl("/genre/$genre"), page)
            tag.isNotEmpty() -> catalog(siteUrl("/tag/$tag"), page)
            else -> {
                val url = siteUrl()
                filters.firstInstance<SectionFilter>().value.takeIf { it.isNotEmpty() }?.let {
                    url.addQueryParameter(it.substringBefore('='), it.substringAfter('='))
                }
                catalog(url, page)
            }
        }
    }

    override fun getFilterList() = filterList(intl)

    private suspend fun catalog(url: HttpUrl.Builder, page: Int): AnimesPage {
        val document = client.get(url.addQueryParameter("page", page.toString()).build()).asJsoup()
        val animes = document.select("article.card").mapNotNull(::cardToSAnime)
        // Search results have no pager, so a full page is the only hint that more exist.
        val hasNextPage = document.selectFirst("a.pager-link:contains(Siguiente)") != null ||
            (url.build().encodedPath == "/search" && animes.size >= SEARCH_PAGE_SIZE)
        return AnimesPage(animes, hasNextPage)
    }

    private fun cardToSAnime(card: Element): SAnime? {
        val watchUrl = card.attr("abs:data-watch-url").ifEmpty { card.selectFirst("a.card-link-overlay")?.absUrl("href") }
            ?.takeIf { it.isNotEmpty() } ?: return null
        return SAnime.create().apply {
            url = detailPath(watchUrl)
            title = card.selectFirst("h3.title")?.text() ?: return null
            thumbnail_url = card.selectFirst("img.poster")?.absUrl("src")
            genre = card.select("a.movie-tag").joinToString { it.text().removePrefix("#") }
        }
    }

    private suspend fun providerCatalog(provider: String, page: Int): AnimesPage {
        val url = siteUrl("/home/providers/sections")
            .addQueryParameter("provider", provider)
            .addQueryParameter("target_lang", LANG)
        if (page > 1) {
            // Each provider tab pages on its own, keyed by an id only the first page reveals.
            providerSections(url.build()).forEach { url.addQueryParameter("tab_pages[${it.tabKey}]", page.toString()) }
        }
        val sections = providerSections(url.build())
        val animes = sections.flatMap { it.items }.map { it.toSAnime() }.distinctBy { it.url }
        return AnimesPage(animes, sections.any { it.items.size >= PROVIDER_PAGE_SIZE })
    }

    private suspend fun providerSections(url: HttpUrl) = client.get(url).parseAs<ProviderSectionsDto>().sections

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val response = client.get(siteUrl(anime.url.substringBefore('?')).withQueryOf(anime.url).build())
        val detailPath = detailPath(response.request.url.toString())
        val document = response.asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, detailPath) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.movie-title")?.text() ?: anime.title
        thumbnail_url = document.selectFirst("img.poster")?.absUrl("src") ?: anime.thumbnail_url
        description = document.selectFirst(".movie-desc")?.text()
        genre = document.select("a.movie-tag-pill").joinToString { it.text().removePrefix("#") }
        initialized = true
    }

    private fun parseEpisodes(document: Document, detailPath: String) = document.select("a.episode-item").mapNotNull { link ->
        val number = link.absUrl("href").toHttpUrl().pathSegments.last().toIntOrNull() ?: return@mapNotNull null
        SEpisode.create().apply {
            url = "$detailPath/$number"
            name = intl.format("episode_name", number)
            episode_number = number.toFloat()
        }
    }.distinctBy { it.url }.sortedByDescending { it.episode_number }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val html = client.get(siteUrl(episode.url).build()).body.string()
        val number = episode.url.substringAfterLast('/').toInt()
        val item = episodeItems(html).firstOrNull { it.number == number } ?: return emptyList()
        val subtitles = listOfNotNull(item.directSubtitleUrl, item.subtitleUrl)
            .filter { it.isNotEmpty() }
            .distinct()
            .map { Track(it, intl["subtitle_spanish"]) }

        val videos = buildList {
            item.resolutions.forEach { add(video(it.streamUrl, it.label, subtitles)) }
            item.playUrl.takeIf { it.isNotEmpty() }?.let { add(video(it, intl["video_original"], subtitles)) }
            item.directPlayUrl.takeIf { it.isNotEmpty() && it != item.playUrl }?.let { add(video(it, intl["video_direct"], subtitles)) }
        }
        return videos.map { Hoster(hosterUrl = it.videoUrl, hosterName = it.videoTitle, videoList = listOf(it)) }
    }

    private fun video(url: String, label: String, subtitles: List<Track>) = Video(
        videoUrl = url,
        videoTitle = label,
        headers = videoHeaders,
        subtitleTracks = subtitles,
    )

    private val videoHeaders get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    // The player keeps every episode's streams in an inline script array rather than in the markup.
    private fun episodeItems(html: String): List<EpisodeItemDto> {
        val start = html.indexOf('[', html.indexOf("episodeItemsRaw").takeIf { it >= 0 } ?: return emptyList())
        var depth = 0
        for (index in start until html.length) {
            when (html[index]) {
                '[' -> depth++
                ']' -> if (--depth == 0) return html.substring(start, index + 1).parseAs()
            }
        }
        return emptyList()
    }

    private fun detailPath(url: String): String {
        val httpUrl = url.toHttpUrl()
        val segments = httpUrl.pathSegments
        return if (segments.take(2) == listOf("detail", "watch")) {
            "/detail/watch/${segments[2]}"
        } else {
            httpUrl.encodedPath + httpUrl.encodedQuery?.let { "?$it" }.orEmpty()
        }
    }

    private fun HttpUrl.Builder.withQueryOf(path: String): HttpUrl.Builder = apply {
        val query = path.substringAfter('?', "").takeIf { it.isNotEmpty() } ?: return@apply
        "https://x/?$query".toHttpUrl().let { parsed ->
            parsed.queryParameterNames.filter { it != "lang" }.forEach { name ->
                setQueryParameter(name, parsed.queryParameter(name))
            }
        }
    }

    companion object {
        private const val LANG = "es-ES"
        private const val BROWSER_CHECK_PEEK = 2048L
        private const val COOKIE_CHECK_NAME = "nd_ck"
        private const val SEARCH_PAGE_SIZE = 24
        private const val PROVIDER_PAGE_SIZE = 24
    }
}
