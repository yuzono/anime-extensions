package eu.kanade.tachiyomi.animeextension.es.hackstore

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.es.hackstore.extractors.VimeosExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Hackstore :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override val streamInterceptors = listOf(VimeosExtractor.Stream)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(pageUrl("peliculas", page))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.let { return animeFromUrl(it) }

        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        val url = when {
            query.isNotBlank() -> pageUrl("", page).newBuilder().addQueryParameter("s", query.trim()).build()
            genre.isNotEmpty() -> pageUrl(genre, page)
            else -> pageUrl("peliculas", page)
        }
        return animesPage(url)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private suspend fun animeFromUrl(url: HttpUrl): AnimesPage {
        val segments = url.encodedPathSegments.filter(String::isNotEmpty)
        if (url.host !in hosts || segments.size != 2 || segments[0] !in CONTENT_TYPES) {
            throw Exception("Unsupported url")
        }
        val anime = SAnime.create().apply { this.url = "/${segments[0]}/${segments[1]}/" }
        return AnimesPage(listOf(getAnimeDetails(anime)), false)
    }

    private val hosts get() = LEGACY_HOSTS + baseUrl.toHttpUrl().host

    // A first page only redirects from /page/1/ to the path itself
    private fun pageUrl(path: String, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        if (path.isNotEmpty()) addPathSegments(path)
        if (page > 1) addPathSegment("page").addPathSegment(page.toString())
        addPathSegment("")
    }.build()

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("div.movie-thumbnail").map(::animeFromElement)
        val hasNextPage = document.selectFirst("div.wp-pagenavi .current ~ a") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        val link = element.selectFirst("a.movie-title")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.attr("title").ifEmpty { link.text() }
        thumbnail_url = element.selectFirst(".poster-pad img")?.absUrl("data-src")
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        // Older urls redirect, so the page itself tells a movie from a series
        val isMovie = document.selectFirst(".serieee") == null
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                (if (isMovie) movieDetailsParse(document) else seriesDetailsParse(document)).apply { url = anime.url }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeListParse(document, anime, isMovie) else episodes,
        )
    }

    private fun movieDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst(".watch-info-header-tl h1")!!.text()
        thumbnail_url = document.selectFirst(".watch-content img.lazy")?.absUrl("data-src")
        val text = document.selectFirst(".watch-text")
        val info = text?.select("> p")?.firstOrNull { it.text().contains("Genero:") }
        val fields = info?.html()?.split(BR_REGEX)?.associate { line ->
            val field = Jsoup.parseBodyFragment(line).text()
            field.substringBefore(":").trim() to field.substringAfter(":", "").trim()
        }.orEmpty()
        genre = info?.select("a[rel=tag]")?.joinToString { it.text() }?.takeIf(String::isNotEmpty)
        author = fields["Director"]?.toNameList()
        artist = fields["Elenco"]?.toNameList()
        description = buildString {
            text?.selectFirst("> p.wp-block-paragraph")?.text()?.removeSurrounding("\"")?.let(::append)
            val extra = listOf("Año", "Duración", "País")
                .mapNotNull { key -> fields[key]?.takeIf(String::isNotEmpty)?.let { "$key: $it" } }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        status = SAnime.COMPLETED
    }

    private fun seriesDetailsParse(document: Document) = SAnime.create().apply {
        val info = document.selectFirst(".serieee")!!
        title = info.selectFirst("h2")!!.text()
        thumbnail_url = document.selectFirst("#movies-block-des img.imghacks")?.absUrl("data-src")
        genre = info.select("#ggenre a[rel=tag]").joinToString { it.text() }.takeIf(String::isNotEmpty)
        description = buildString {
            val plot = document.selectFirst("#pcontent")?.text()?.takeIf(String::isNotEmpty)
                ?: document.selectFirst("#zcontent")?.text()?.takeIf(String::isNotEmpty)
            plot?.let(::append)
            info.selectFirst("sub")?.text()?.takeIf(String::isNotEmpty)?.let {
                if (isNotEmpty()) append("\n\n")
                append(it)
            }
        }.takeIf(String::isNotEmpty)
        status = SAnime.UNKNOWN
    }

    private fun String.toNameList(): String? = split(',').map(String::trim).filter(String::isNotEmpty)
        .joinToString().takeIf(String::isNotEmpty)

    // ============================== Episodes ==============================

    private fun episodeListParse(document: Document, anime: SAnime, isMovie: Boolean): List<SEpisode> {
        if (isMovie) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Película"
                    episode_number = 1F
                },
            )
        }

        return document.select("div.movie-thumbnail > .movie-back > a[href*=/episodio/]")
            .mapIndexed { index, link ->
                SEpisode.create().apply {
                    setUrlWithoutDomain(link.absUrl("href"))
                    name = EPISODE_REGEX.find(link.attr("href"))?.destructured
                        ?.let { (season, episode) -> "T$season - E$episode" }
                        ?: link.parent()!!.selectFirst("h3")!!.text()
                    episode_number = (index + 1).toFloat()
                    preview_url = link.selectFirst("img")?.absUrl("data-src")?.takeIf(String::isNotEmpty)
                }
            }
            .reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val audioLabels = document.select("a[data-language-target]")
            .associate { it.attr("data-language-target") to it.text() }

        val servers = document.select("ul[data-source-group]").flatMap { group ->
            val slug = group.attr("data-source-group")
            val language = Language.fromSlug(slug)
            val audio = audioLabels[slug] ?: slug.replace('-', ' ')
            group.select("a.playr[data-player-src]").map { link ->
                val server = link.ownText()
                val quality = link.selectFirst(".source-quality")?.text().orEmpty()
                val name = buildString {
                    append(language.tag, " ", server.replaceFirstChar(Char::uppercase))
                    if (quality.isNotEmpty()) append(" (", quality, ")")
                }
                Server(name, audio, server, language, link.absUrl("data-player-src"))
            }
        }

        // Two audio groups may offer the same server in the same quality
        val duplicates = servers.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
        // WebView-sniffed servers only load when picked, unless nothing else is offered
        val eagerOnly = servers.any { it.isEager }
        return servers.map { server ->
            Hoster(
                hosterUrl = server.url,
                hosterName = if (server.name in duplicates) "${server.name} - ${server.audio}" else server.name,
                internalData = server.language.tag,
                lazy = eagerOnly && !server.isEager,
            )
        }
    }

    private class Server(val name: String, val audio: String, server: String, val language: Language, val url: String) {
        val isEager = EAGER_SERVERS.any { server.contains(it, true) }
    }

    private val vimeosExtractor by lazy { VimeosExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val playerUrl = playerUrl(hoster.hosterUrl) ?: return@withContext emptyList()
        val host = playerUrl.toHttpUrl().host
        when {
            host.contains("vimeos") -> vimeosExtractor.videosFromUrl(playerUrl) { "Vimeos - $it" }
            host.contains("voe") -> voeExtractor.videosFromUrl(playerUrl)
            else -> universalExtractor.videosFromUrl(playerUrl, headers)
        }
    }

    // The player page sends the browser on to the embed once its overlay is clicked
    private suspend fun playerUrl(url: String): String? = client.get(url).useAsJsoup()
        .selectFirst("script:containsData(function don)")?.data()
        ?.let { REDIRECT_REGEX.find(it)?.groupValues?.get(1) }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.internalData == language }
                .thenByDescending { it.hosterName.contains(server, true) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { RESOLUTION_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private enum class Language(val tag: String) {
        LATINO("[LAT]"),
        CASTELLANO("[CAST]"),
        SUBTITULADO("[SUB]"),
        ;

        companion object {
            // Slugs list the audio languages first, e.g. latino-ingles or japones-subtitulos-latino
            fun fromSlug(slug: String): Language = when {
                slug.contains("subtitul") || slug.startsWith("japones") -> SUBTITULADO
                slug.startsWith("castellano") -> CASTELLANO
                slug.startsWith("latino") -> LATINO
                slug.contains("castellano") -> CASTELLANO
                slug.contains("latino") -> LATINO
                else -> SUBTITULADO
            }
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = Language.entries.map { it.tag }.toTypedArray()
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST.map { "${it}p" }.toTypedArray()
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private val LEGACY_HOSTS = setOf("hackstore.fo", "www.hackstore.fo", "hackstore.ac", "www.hackstore.ac")
        private val CONTENT_TYPES = setOf("peliculas", "series", "animes")
        private val EAGER_SERVERS = listOf("vimeos", "voe")

        private val BR_REGEX = Regex("""<br\s*/?>""")
        private val EPISODE_REGEX = Regex("""-(\d+)x(\d+)/?$""")
        private val REDIRECT_REGEX = Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val RESOLUTION_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("Latino", "Castellano", "Subtitulado")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vimeos"
        private val SERVER_LIST = arrayOf("Vimeos", "Voe", "VideoApp")
    }
}
