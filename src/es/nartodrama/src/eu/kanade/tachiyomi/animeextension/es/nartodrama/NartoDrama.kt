package eu.kanade.tachiyomi.animeextension.es.nartodrama

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

@Source
abstract class NartoDrama :
    AniSource(),
    ConfigurableAnimeSource {

    // The site has no listing by date: whatever the sort value, it returns the popular one.
    override val supportsLatest = false

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    private val preferences by getPreferencesLazy()

    private val siteLanguage get() = preferences.getString(PREF_LANGUAGE_KEY, DEFAULT_LANGUAGE)!!

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)
        .addCookie(COOKIE_CHECK_NAME to cookieCheckValue)
        .addInterceptor(::requireBrowserCheck)

    // The site's check script only stores a random value to prove cookies work, then reloads; this is
    // the same value it would write.
    private val cookieCheckValue by lazy {
        System.currentTimeMillis().toString(36) + (1..8).map { "0123456789abcdefghijklmnopqrstuvwxyz".random() }.joinToString("")
    }

    // Both pages answer 200. The "Loading" one only shows up if the check changes.
    private fun requireBrowserCheck(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val isHtml = response.header("Content-Type")?.startsWith("text/html") == true
        if (!isHtml) return response
        val pageStart = response.peekBody(BROWSER_CHECK_PEEK).string()
        val problem = when {
            "<title>Loading" in pageStart -> "browser_check_required"
            "<title>Turn off VPN" in pageStart -> "vpn_blocked"
            else -> return response
        }
        response.close()
        throw IOException(intl[problem])
    }

    // The server answers 502 to some pages when lang isn't the first parameter.
    private fun siteUrl(path: String, language: String = siteLanguage) = "$baseUrl${path.substringBefore('?')}?lang=$language".toHttpUrl().newBuilder().withQueryOf(path)

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalog(siteUrl(POPULAR_PATH), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            return catalog(siteUrl("/search").addQueryParameter("q", query.trim()), page)
        }
        val provider = filters.firstInstance<ProviderFilter>().value
        val genre = filters.firstInstance<GenreFilter>().value
        val tag = filters.firstInstance<TagFilter>().value
        return when {
            provider.isNotEmpty() -> providerCatalog(providerTabs(provider), page)
            genre.isNotEmpty() -> catalog(siteUrl("/genre/$genre"), page)
            tag.isNotEmpty() -> catalog(siteUrl("/tag/$tag"), page)
            else -> catalog(siteUrl(filters.firstInstance<SectionFilter>().value), page)
        }
    }

    override fun getFilterList() = filterList(intl, siteLanguage)

    private suspend fun catalog(url: HttpUrl.Builder, page: Int): AnimesPage {
        val document = client.get(url.addQueryParameter("page", page.toString()).build()).asJsoup()
        val animes = document.select("article.card").mapNotNull(::cardToSAnime)
        // Search results have no pager, so a full page is the only hint that more exist.
        val hasNextPage = document.selectFirst(".pager > a.pager-link[href]:last-child") != null ||
            (url.build().encodedPath == "/search" && animes.size >= SEARCH_PAGE_SIZE)
        return AnimesPage(animes, hasNextPage)
    }

    private fun cardToSAnime(card: Element): SAnime? {
        val watchUrl = card.attr("abs:data-watch-url").ifEmpty { card.selectFirst("a.card-link-overlay")?.absUrl("href") }
            ?.takeIf { it.isNotEmpty() } ?: return null
        return SAnime.create().apply {
            url = detailPath(watchUrl.toHttpUrl())
            title = card.selectFirst("h3.title")?.text() ?: return null
            thumbnail_url = card.selectFirst("img.poster")?.absUrl("src")
            genre = card.select("a.movie-tag").joinToString { it.text().removePrefix("#") }
        }
    }

    private suspend fun providerTabs(provider: String): ProviderTabs {
        val language = siteLanguage
        val url = providerUrl(provider, language).build()
        val sections = providerSections(url)
        if (language == FALLBACK_LANGUAGE || sections.any { it.items.isNotEmpty() }) return ProviderTabs(url, sections)
        // Some platforms have nothing in the chosen language, but their English titles open and play the same way.
        val fallbackUrl = providerUrl(provider, FALLBACK_LANGUAGE).build()
        return ProviderTabs(fallbackUrl, providerSections(fallbackUrl))
    }

    private suspend fun providerCatalog(tabs: ProviderTabs, page: Int): AnimesPage {
        val firstPage = tabs.sections.toAnimes()
        if (page == 1) return AnimesPage(firstPage, firstPage.isNotEmpty())

        // Each provider tab pages on its own, keyed by an id only the first page reveals.
        val url = tabs.url.newBuilder().apply { tabs.sections.forEach { addQueryParameter("tab_pages[${it.tabKey}]", page.toString()) } }.build()
        // Providers without pagination answer every page with the first one.
        val knownUrls = firstPage.map { it.url }.toSet()
        val animes = providerSections(url).toAnimes().filter { it.url !in knownUrls }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    private fun providerUrl(provider: String, language: String) = siteUrl("/home/providers/sections", language)
        .addQueryParameter("provider", provider)
        .addQueryParameter("target_lang", language)

    private fun List<ProviderSectionDto>.toAnimes() = flatMap { it.items }.map { it.toSAnime() }.distinctBy { it.url }

    private suspend fun providerSections(url: HttpUrl) = client.get(url).parseAs<ProviderSectionsDto>().sections

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val response = client.get(siteUrl(anime.url).build())
        val titlePath = titlePath(response.request.url)
        val html = response.body.string()
        val document = Jsoup.parse(html, response.request.url.toString())
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, PlayerPage(html), titlePath) else episodes,
        )
    }

    // Titles the site hasn't imported yet open straight in the player, so most of their details only come from the catalog.
    private fun parseDetails(document: Document, anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.movie-title, h1.desktop-title")?.text() ?: anime.title
        thumbnail_url = document.selectFirst("img.poster")?.absUrl("src") ?: anime.thumbnail_url
        description = document.selectFirst(".movie-desc")?.text() ?: anime.description
        genre = document.select("a.movie-tag-pill").joinToString { it.text().removePrefix("#") }.ifEmpty { anime.genre }
        if (isMovie(document)) status = SAnime.COMPLETED
        initialized = true
    }

    // Movies have a play button instead of an episode list.
    private fun isMovie(document: Document) = document.selectFirst("a.episode-item") == null && document.selectFirst("a.watch-first") != null

    private fun parseEpisodes(document: Document, player: PlayerPage, titlePath: String): List<SEpisode> {
        if (isMovie(document)) return listOf(episode(titlePath, 1, intl["movie_name"]))
        val numbers = document.select("a.episode-item").mapNotNull { it.absUrl("href").toHttpUrl().pathSegments.last().toIntOrNull() }
            .ifEmpty { player.episodes.map { it.number } }
        return numbers.distinct().sortedDescending().map { episode(titlePath, it, intl.format("episode_name", it)) }
    }

    private fun episode(titlePath: String, number: Int, name: String) = SEpisode.create().apply {
        url = "$titlePath/$number"
        this.name = name
        episode_number = number.toFloat()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val number = episode.url.substringAfterLast('/').toInt()
        // Stream urls expire, so a cached page is of no use.
        val page = PlayerPage(client.get(siteUrl(episode.url).build(), CacheControl.FORCE_NETWORK).body.string())
        val videos = page.episodes.firstOrNull { it.number == number }?.let { workingVideos(it) }.orEmpty()
            .ifEmpty { workingVideos(refreshedStreams(page, number)) }
            .ifEmpty { throw IOException(intl["stream_unavailable"]) }
        return videos.map { Hoster(hosterUrl = it.videoUrl, hosterName = it.videoTitle, videoList = listOf(it)) }
    }

    private suspend fun refreshedStreams(page: PlayerPage, number: Int): EpisodeItemDto {
        val url = page.refreshUrl(number) ?: throw IOException(intl["stream_unavailable"])
        val refreshHeaders = headers.newBuilder().set("Accept", "application/json").build()
        return client.get(url, refreshHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            // It answers 404 when the platform has no stream and 429 when the same episode was just refreshed.
            if (!response.isSuccessful) throw IOException(intl["stream_unavailable"])
            response.parseAs()
        }
    }

    /** The streams of [item] that respond, as the platforms' own urls are often expired. The site's copy goes first. */
    private suspend fun workingVideos(item: EpisodeItemDto): List<Video> {
        val direct = item.directPlayUrl to intl["video_direct"]
        val streams = buildList {
            if (item.hasLocalCopy) add(direct)
            item.resolutions?.forEach { add(it.streamUrl to it.label) }
            add(item.playUrl to intl["video_original"])
            if (!item.hasLocalCopy) add(direct)
        }
        val subtitles = subtitleTracks(item)
        val audio = listOfNotNull(absoluteUrl(item.audioUrl)?.let { Track(it, intl["audio_original"]) })
        return streams.mapNotNull { (url, label) -> absoluteUrl(url)?.let { it to label } }
            .distinctBy { it.first }
            .parallelMapNotNull { (url, label) ->
                if (!responds(url)) return@parallelMapNotNull null
                Video(videoUrl = url, videoTitle = label, headers = headers, subtitleTracks = subtitles, audioTracks = audio)
            }
    }

    // Goes through the app's client because the streams aren't on the site, whose rate limit would only slow this down.
    private suspend fun responds(url: String): Boolean = try {
        val probeHeaders = headers.newBuilder().set("Range", "bytes=0-1").build()
        probeClient.get(url, probeHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.isSuccessful }
    } catch (_: IOException) {
        false
    }

    private val probeClient by lazy { network.client.newBuilder().callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build() }

    /** The language of the settings first, then Spanish and English. The selected language, which may be any other, also has a direct url that fails less. */
    private fun subtitleTracks(item: EpisodeItemDto): List<Track> {
        val priority = listOf(siteLanguage.substringBefore('-')) + SUBTITLE_PRIORITY
        return item.subtitles.orEmpty()
            .sortedBy { subtitle -> priority.indexOf(subtitle.language.substringBefore('-')).takeIf { it >= 0 } ?: priority.size }
            .mapNotNull { subtitle ->
                val direct = item.directSubtitleUrl?.takeIf { it.isNotEmpty() && subtitle.url == item.subtitleUrl }
                absoluteUrl(direct ?: subtitle.url)?.let { Track(it, subtitle.label) }
            }
    }

    private fun absoluteUrl(url: String?) = url?.takeIf { it.isNotEmpty() }?.let { baseUrl.toHttpUrl().resolve(it)?.toString() }

    // /detail/watch/<slug> or, for titles not imported yet, /detail/dummy/<provider>/<id>
    private fun titlePath(url: HttpUrl) = "/" + url.pathSegments.take(if (url.pathSegments.getOrNull(1) == "dummy") 4 else 3).joinToString("/")

    // The import links of titles not on the site yet only work with their query.
    private fun detailPath(url: HttpUrl) = if (url.encodedPath.startsWith("/detail/watch/")) titlePath(url) else url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()

    private fun HttpUrl.Builder.withQueryOf(path: String): HttpUrl.Builder = apply {
        val query = path.substringAfter('?', "").takeIf { it.isNotEmpty() } ?: return@apply
        "https://x/?$query".toHttpUrl().let { parsed ->
            parsed.queryParameterNames.filter { it != "lang" }.forEach { name ->
                setQueryParameter(name, parsed.queryParameter(name))
            }
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = DEFAULT_LANGUAGE,
            title = intl["pref_language"],
            summary = "%s",
            entries = LANGUAGES.map { it.first },
            entryValues = LANGUAGES.map { it.second },
        )
    }

    /** The tabs [provider] shows when the site is in [language], with the url that pages them. */
    private class ProviderTabs(
        val url: HttpUrl,
        val sections: List<ProviderSectionDto>,
    )

    companion object {
        private const val PREF_LANGUAGE_KEY = "pref_site_language"
        private const val DEFAULT_LANGUAGE = "es-ES"
        private const val FALLBACK_LANGUAGE = "en-US"
        private const val BROWSER_CHECK_PEEK = 2048L
        private const val COOKIE_CHECK_NAME = "nd_ck"
        private const val SEARCH_PAGE_SIZE = 24
        private const val PROBE_TIMEOUT_SECONDS = 10L
        private val SUBTITLE_PRIORITY = listOf("es", "en")
    }
}
