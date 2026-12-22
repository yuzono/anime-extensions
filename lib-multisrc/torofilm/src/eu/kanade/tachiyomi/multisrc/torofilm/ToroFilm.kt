package eu.kanade.tachiyomi.multisrc.torofilm

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Sites on the TOROFILM WordPress theme: `/series/` and `/movies/` archives, seasons loaded through
 * the `action_select_season` ajax action and `/episode/<slug>-<season>x<episode>/` pages whose
 * players are iframes in `#options-<n>` tabs.
 */
abstract class ToroFilm :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().set("Referer", "$baseUrl/")

    // Built on each use, so a change of a custom base url applies at once
    protected val docHeaders: Headers
        get() = headersBuilder().build()

    protected val preferences by getPreferencesLazy()

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listingPage("$baseUrl/series/page/$page/")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.let { return searchByUrl(it.toString()) }

        if (query.isNotBlank()) {
            val path = if (page > 1) "/page/$page/" else "/"
            val url = "$baseUrl$path".toHttpUrl().newBuilder().addQueryParameter("s", query).build()
            val document = client.get(url, docHeaders).useAsJsoup()
            // Unlike the archives, search results have no rel=next link, only numbered ones
            val hasNextPage = document.selectFirst("a[href*=/page/${page + 1}/]") != null
            return AnimesPage(animesFromDocument(document), hasNextPage)
        }

        val category = filters.filterIsInstance<CategoryFilter>().firstNotNullOfOrNull { it.toUriPart().ifEmpty { null } }
        val path = category?.let { "category/$it" }
            ?: filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()
            ?: "series"
        return listingPage("$baseUrl/$path/page/$page/")
    }

    private suspend fun searchByUrl(url: String): AnimesPage {
        val httpUrl = url.toHttpUrl()
        if (httpUrl.host != baseUrl.toHttpUrl().host) throw Exception("Unsupported url")
        val type = httpUrl.pathSegments.firstOrNull()
        val path = when (type) {
            "series", "movies" -> httpUrl.encodedPath
            // An episode page links back to its series
            "episode" -> client.get(url, docHeaders).useAsJsoup()
                .selectFirst("a[href*=/series/]")?.absUrl("href")?.toHttpUrl()?.encodedPath
                ?: throw Exception("Unsupported url")
            else -> throw Exception("Unsupported url")
        }
        val anime = SAnime.create().apply { this.url = path }
        val document = client.get(getAnimeUrl(anime), docHeaders).useAsJsoup()
        return AnimesPage(listOf(animeDetailsParse(document).apply { this.url = path }), false)
    }

    protected suspend fun listingPage(url: String): AnimesPage {
        val document = client.get(url, docHeaders).useAsJsoup()
        return AnimesPage(animesFromDocument(document), document.selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    protected open val animeItemSelector = "article.post, article.tr-movie-card"

    protected open fun animesFromDocument(document: Document): List<SAnime> = document.select(animeItemSelector)
        .mapNotNull(::animeFromElement)
        .distinctBy { it.url }

    protected open fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst("a[href*=/series/], a[href*=/movies/]") ?: return null
        val image = element.selectFirst("img")
        val title = element.selectFirst("h2, h3, .entry-title")?.text()?.ifEmpty { null }
            ?: image?.attr("alt")?.removePrefix("Image ")?.ifEmpty { null }
            ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            this.title = title
            thumbnail_url = image?.imageUrl()
        }
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the filters"),
        TypeFilter(),
        AnimeFilter.Separator(),
        AnimeFilter.Header("A category overrides the type"),
        CategoryFilter("Language", languageCategories),
        CategoryFilter("Genre", genreCategories),
        CategoryFilter("Network", networkCategories),
    )

    protected open val languageCategories = ToroFilmFilters.LANGUAGES
    protected open val genreCategories = ToroFilmFilters.GENRES
    protected open val networkCategories = ToroFilmFilters.NETWORKS

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), docHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    protected open fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.getElementsByAttributeValue("alt", "Image $title").firstOrNull()?.imageUrl()
        genre = document.select("a[href*=/category/genre/]").map { it.text() }
            .filter(String::isNotEmpty).distinct().joinToString().ifEmpty { null }
        author = document.select("a[href*=/category/network/]").map { it.text() }
            .filter(String::isNotEmpty).distinct().joinToString().ifEmpty { null }
        status = if (document.location().contains("/movies/")) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildString {
            document.selectFirst("#overview-text, div.description, .overview-text")?.text()?.ifEmpty { null }
                ?.let(::append)
                ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.let(::append)
            val languages = document.select("a[href*=/category/language/]").map { it.text() }
                .filter(String::isNotEmpty).distinct()
            if (languages.isNotEmpty()) append("\n\nLanguages: ${languages.joinToString()}")
        }.trim()
        initialized = true
    }

    // ============================== Episodes ==============================

    protected open suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        // A movie plays on its own page
        if (anime.url.startsWith("/movies/")) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        val seasons = document.select("[data-post][data-season]")
            .distinctBy { it.attr("data-season") }
        val episodes = if (seasons.isEmpty()) {
            episodesFromDocument(document.selectFirst("#episode_by_temp") ?: document)
        } else {
            coroutineScope {
                seasons.map { season ->
                    async {
                        val url = "$baseUrl/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
                            .addQueryParameter("action", "action_select_season")
                            .addQueryParameter("season", season.attr("data-season"))
                            .addQueryParameter("post", season.attr("data-post"))
                            .build()
                        client.get(url, ajaxHeaders).useAsJsoup().let(::episodesFromDocument)
                    }
                }.awaitAll().flatten()
            }
        }
        return episodes.distinctBy { it.url }
            .sortedWith(compareByDescending<SEpisode> { seasonOf(it) }.thenByDescending { it.episode_number })
    }

    private val ajaxHeaders: Headers
        get() = headersBuilder().set("X-Requested-With", "XMLHttpRequest").build()

    protected open fun episodesFromDocument(document: Element): List<SEpisode> = document.select("article.episodes, article:has(a[href*=/episode/])")
        .mapNotNull { element ->
            val link = element.selectFirst("a[href*=/episode/]") ?: return@mapNotNull null
            val href = link.absUrl("href")
            // Some episodes have no -SxE suffix in their url; their card still shows it
            val (season, number) = (EPISODE_REGEX.find(href) ?: element.selectFirst(".num-epi")?.text()?.let(NUM_EPI_REGEX::find))
                ?.destructured ?: return@mapNotNull null
            val title = element.selectFirst(".entry-title")?.text()?.takeUnless { GENERIC_TITLE_REGEX.containsMatchIn(it) }
            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = number.toFloatOrNull() ?: 0F
                name = buildString {
                    append("S$season E$number")
                    if (!title.isNullOrEmpty()) append(" - $title")
                }
            }
        }

    protected fun seasonOf(episode: SEpisode): Int = NAME_SEASON_REGEX.find(episode.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), docHeaders, CacheControl.FORCE_NETWORK).useAsJsoup()
        val embeds = document.select("div[id^=options-] iframe, .video-player iframe")
            .mapNotNull { iframe -> iframe.attr("abs:data-src").ifEmpty { iframe.attr("abs:src") }.ifEmpty { null } }
            .distinct()

        return embeds.flatMapIndexed { index, url -> hostersFromEmbed(url, index + 1) }
            .sortHosters()
    }

    /**
     * One hoster per embed the source can play, except the theme's language players, which list one
     * embed per language.
     */
    protected open fun hostersFromEmbed(url: String, index: Int): List<Hoster> {
        val embedUrl = unwrapEmbed(url)
        val httpUrl = embedUrl.toHttpUrlOrNull() ?: return emptyList()
        // queryParameter decodes '+' to a space, which Base64 would skip
        val data = httpUrl.queryParameter("data")?.replace(' ', '+')
        if (data != null && httpUrl.encodedPath.endsWith(".php")) {
            val links = runCatching {
                Base64.decode(data, Base64.DEFAULT).toString(Charsets.UTF_8).parseAs<List<LanguageLink>>()
            }.getOrNull()
            if (links != null) {
                return links.mapNotNull { link ->
                    val linkUrl = link.link?.takeIf(::isSupportedEmbed) ?: return@mapNotNull null
                    val name = listOfNotNull(link.language, hostLabel(linkUrl)).joinToString(" - ")
                    Hoster(hosterUrl = linkUrl, hosterName = name, internalData = linkUrl)
                }
            }
        }
        if (!isSupportedEmbed(embedUrl)) return emptyList()

        val name = when {
            DUB_PLAYER in httpUrl.encodedPath -> "Multi-Audio - Abyss"
            FireplayerExtractor.isFireplayerUrl(embedUrl) -> "Multi-Audio - ${hostLabel(embedUrl)}"
            else -> "Server $index - ${hostLabel(embedUrl)}"
        }
        return listOf(Hoster(hosterUrl = embedUrl, hosterName = name, internalData = embedUrl))
    }

    /** The player url behind a site's own proxy page, if it wraps one. */
    protected open fun unwrapEmbed(url: String): String = url

    protected open fun isSupportedEmbed(url: String): Boolean {
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        val host = httpUrl.host
        return FireplayerExtractor.isFireplayerUrl(url) ||
            AbyssExtractor.isAbyssHost(host) ||
            DUB_PLAYER in httpUrl.encodedPath ||
            "vidmoly" in host ||
            filemoonHosts.any { it in host }
    }

    /** Hosts of Filemoon players, Byse's included, matched as substrings. */
    protected open val filemoonHosts = listOf("filemoon", "cybervynx", "byse")

    // Byse lists download pages (`/d/<id>[/<name>]`); the extractor expects the `/e/<id>` embed
    private fun filemoonEmbedUrl(url: String): String {
        val httpUrl = url.toHttpUrl()
        if (!httpUrl.host.contains("byse")) return url
        val segments = httpUrl.pathSegments.filter(String::isNotEmpty)
        val id = segments.getOrNull(1) ?: segments.firstOrNull() ?: return url
        return httpUrl.newBuilder().encodedPath("/e/$id").query(null).build().toString()
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val host = url.toHttpUrl().host
        val prefix = "${hoster.hosterName} - "
        return when {
            FireplayerExtractor.isFireplayerUrl(url) -> firePlayerExtractor.videosFromUrl(url, "$baseUrl/", prefix)
            AbyssExtractor.isAbyssHost(host) -> abyssExtractor.videosFromUrl(url, prefix)
            DUB_PLAYER in url -> {
                val src = client.get(url, docHeaders).bodyString().let { DUB_PLAYER_SRC_REGEX.find(it) }
                    ?.groupValues?.get(1)?.replace("\\/", "/")
                    ?: return emptyList()
                abyssExtractor.videosFromUrl(src, prefix)
            }
            "vidmoly" in host -> vidMolyExtractor.videosFromUrl(url, prefix)
            filemoonHosts.any { it in host } -> withContext(Dispatchers.IO) {
                filemoonExtractor.videosFromUrl(filemoonEmbedUrl(url), prefix, docHeaders, "$baseUrl/")
            }
            else -> extraVideosFromUrl(url, prefix)
        }.sortVideos()
    }

    /** Videos of an embed [isSupportedEmbed] accepts but the theme does not handle itself. */
    protected open suspend fun extraVideosFromUrl(url: String, prefix: String): List<Video> = emptyList()

    protected val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    protected val firePlayerExtractor by lazy { FireplayerExtractor(client, headers) }
    protected val filemoonExtractor by lazy { FilemoonExtractor(client) }
    protected val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }

    private fun hostLabel(url: String): String = url.toHttpUrlOrNull()?.host
        ?.removePrefix("www.")?.removePrefix("player.")?.removePrefix("play.")
        ?.substringBefore('.')
        ?.replaceFirstChar(Char::uppercase)
        ?: "Player"

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(language, true) || it.hosterName.startsWith("Multi-Audio") }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    @Serializable
    private class LanguageLink(val language: String? = null, val link: String? = null)

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = PREF_LANGUAGE_VALUES
            entryValues = PREF_LANGUAGE_VALUES
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = PREF_QUALITY_VALUES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================

    protected fun Element.imageUrl(): String? = sequenceOf("data-src", "data-lazy-src", "src")
        .firstOrNull { attr(it).let { value -> value.isNotEmpty() && !value.startsWith("data:") } }
        ?.let { name -> absUrl(name).ifEmpty { attr(name) } }

    companion object {
        private const val NEXT_PAGE_SELECTOR = "link[rel=next], a.next.page-numbers"
        private const val DUB_PLAYER = "/dub-player/"
        private val DUB_PLAYER_SRC_REGEX = Regex(""""src"\s*:\s*"([^"]+)"""")
        private val EPISODE_REGEX = Regex("""-(\d+)x(\d+)/?$""")
        private val NUM_EPI_REGEX = Regex("""(\d+)\s*x\s*(\d+)""")
        private val NAME_SEASON_REGEX = Regex("""^S(\d+) E""")
        private val GENERIC_TITLE_REGEX = Regex("""\d+x\d+$""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "Hindi"
        private val PREF_LANGUAGE_VALUES = arrayOf("Hindi", "Tamil", "Telugu", "Malayalam", "Bengali", "English", "Japanese")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_VALUES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
