package eu.kanade.tachiyomi.animeextension.es.pelisforte

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class PelisForte :
    AniSource(),
    ConfigurableAnimeSource {

    // The site only lists its movies from newest to oldest, so that is the popular list.
    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing("todas-las-peliculas", page)

    private suspend fun getListing(path: String, page: Int): AnimesPage {
        val pagePath = if (page > 1) "/page/$page" else ""
        return getListing("$baseUrl/$path$pagePath".toHttpUrl())
    }

    private suspend fun getListing(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        return AnimesPage(
            animes = document.select("#movies-a li[id^=post-] article").toSAnimeList(),
            hasNextPage = document.selectFirst(".pagination .current ~ a.page-link") != null,
        )
    }

    private fun Elements.toSAnimeList(): List<SAnime> = mapNotNull { element ->
        val link = element.selectFirst("a.lnk-blk[href]") ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = element.selectFirst(".entry-title")!!.text()
            thumbnail_url = element.selectFirst(".post-thumbnail img")?.imageUrl()
            update_strategy = updateStrategy()
        }
    }

    /** The largest image in `srcset`, which lists them from the smallest up. Older entries only have a `src`. */
    private fun Element.imageUrl(): String? = attr("srcset").substringAfterLast(',').trim().substringBefore(' ')
        .ifEmpty { absUrl("src") }
        .ifEmpty { null }

    private fun SAnime.isSeries() = url.startsWith("/serie/")

    private fun SAnime.updateStrategy() = if (isSeries()) AnimeUpdateStrategy.ALWAYS_UPDATE else AnimeUpdateStrategy.ONLY_FETCH_ONCE

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (filters.firstInstanceOrNull<SeriesFilter>()?.state == true) {
            return getListing(SERIES_PATH, page)
        }

        val selected = filters.filterIsInstance<QueryFilter>().filter { it.value.isNotEmpty() }
        if (query.isBlank() && selected.isEmpty()) return getPopularAnime(page)

        // With an empty search the page lists everything the filters let through
        val url = "$baseUrl/page/$page".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .apply { selected.forEach { addQueryParameter(it.queryName, it.value) } }
            .build()
        return getListing(url)
    }

    override fun getFilterList(): AnimeFilterList = getPelisForteFilters()

    // ========================= Details & Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnime(anime) else anime,
            episodes = when {
                !fetchEpisodes -> episodes
                anime.isSeries() -> document.fetchSeriesEpisodes(getAnimeUrl(anime))
                else -> listOf(document.toMovieEpisode(anime.url))
            },
        )
    }

    private fun Document.toSAnime(anime: SAnime) = SAnime.create().apply {
        val article = selectFirst("article.single")!!
        url = anime.url
        title = article.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = article.selectFirst(".post-thumbnail img")?.imageUrl() ?: anime.thumbnail_url
        genre = article.select(".genres a").joinToString { it.text() }.ifEmpty { null }
        author = article.credits("Director")
        artist = article.credits("Actores")
        status = if (isSeries()) SAnime.UNKNOWN else SAnime.COMPLETED
        update_strategy = updateStrategy()
        description = buildList {
            addAll(article.select(".description p").eachText())
            val extra = listOf(
                "Año" to article.selectFirst(".entry-meta .year"),
                "Duración" to article.selectFirst(".entry-meta .duration"),
                "TMDB" to article.selectFirst(".vote .num"),
            ).mapNotNull { (label, element) ->
                // The site shows an unknown value as "0h 0m" or "0".
                element?.text()?.takeIf { text -> text.any { it in '1'..'9' } }?.let { "$label: $it" }
            }
            if (extra.isNotEmpty()) add(extra.joinToString("\n"))
        }.joinToString("\n\n")
        initialized = true
    }

    private fun Element.credits(label: String): String? = select("aside li:has(> span:contains($label)) p a")
        .joinToString { it.text() }
        .ifEmpty { null }

    private fun Document.toMovieEpisode(movieUrl: String) = SEpisode.create().apply {
        url = movieUrl
        name = "Película"
        episode_number = 1F
        val published = selectFirst("script[type=application/ld+json]")?.data()
            ?.let { PUBLISHED_REGEX.find(it) }?.groupValues?.get(1)
        date_upload = DATE_FORMAT.tryParse(published)
    }

    /** The page only has the episodes of its newest season, the others are loaded when picked. */
    private suspend fun Document.fetchSeriesEpisodes(seriesUrl: String): List<SEpisode> {
        val shownSeason = selectFirst(".choose-season .n_s")?.text()
        val (shown, others) = select(".sel-temp a[data-season]")
            .map { it.attr("data-season") to it.attr("data-post") }
            .partition { (season) -> season == shownSeason }

        val seasons = shown.map { (season) -> season to select("#episode_by_temp article") } +
            if (others.isEmpty()) emptyList() else fetchSeasons(seriesUrl, others)

        return seasons.sortedBy { (season) -> season.toIntOrNull() ?: 0 }
            .flatMap { (_, elements) -> elements.toEpisodes() }
            .onEachIndexed { index, episode -> episode.episode_number = (index + 1).toFloat() }
            .reversed()
    }

    private suspend fun Document.fetchSeasons(
        seriesUrl: String,
        seasons: List<Pair<String, String>>,
    ): List<Pair<String, Elements>> {
        suspend fun fetchAll(nonce: String) = seasons.parallelMap { (season, post) ->
            season to fetchSeason(seriesUrl, post, season, nonce).select("article")
        }

        return try {
            fetchAll(nonce())
        } catch (e: HttpException) {
            if (e.code != 403) throw e
            // The site caches its pages for hours, so the nonce may have expired: a new query gets a new page
            val freshUrl = seriesUrl.toHttpUrl().newBuilder()
                .addQueryParameter("nocache", System.currentTimeMillis().toString())
                .build()
            fetchAll(client.get(freshUrl).useAsJsoup().nonce())
        }
    }

    private fun Document.nonce(): String = select("script")
        .firstNotNullOfOrNull { NONCE_REGEX.find(it.data()) }
        ?.groupValues?.get(1).orEmpty()

    private suspend fun fetchSeason(seriesUrl: String, post: String, season: String, nonce: String): Document {
        val ajaxHeaders = headers.newBuilder()
            .set("Referer", seriesUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val body = FormBody.Builder()
            .add("action", "action_select_season")
            .add("nonce", nonce)
            .add("season", season)
            .add("post", post)
            .build()
        return client.post("$baseUrl/wp-admin/admin-ajax.php", ajaxHeaders, body).useAsJsoup()
    }

    private fun Elements.toEpisodes(): List<SEpisode> = mapNotNull { element ->
        val link = element.selectFirst("a.lnk-blk[href]") ?: return@mapNotNull null
        SEpisode.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            // "4x1"
            val number = element.selectFirst(".num-epi")!!.text()
            name = "T${number.substringBefore('x')} - Episodio ${number.substringAfter('x')}"
        }
    }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(getAnimeUrl(anime)).useAsJsoup()
            .select(".owl-carousel article.movies")
            .toSAnimeList()
        return if (animes.isEmpty()) emptyList() else listOf(Related("Recomendadas", animes))
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val preferredLanguage = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val preferredServer = getPreferredServer()

        return document.select(".aa-tbs-video a[href^=#options-]")
            .mapNotNull { it.toPlayer(document) }
            .sortedWith(
                compareByDescending<Player> { it.language == preferredLanguage }
                    .thenByDescending { it.server.label == preferredServer },
            )
            .mapIndexed { index, player ->
                Hoster(
                    hosterUrl = player.url,
                    hosterName = "${player.language} ${player.server.label}".trim(),
                    internalData = player.server.name,
                    // Only the preferred few load before the player opens
                    lazy = index >= EAGER_HOSTERS,
                )
            }
    }

    private class Player(val url: String, val language: String, val server: Server)

    private fun Element.toPlayer(document: Document): Player? {
        // "Byse -Español Latino"
        val label = selectFirst(".server")?.text() ?: return null
        val server = Server.fromSiteName(label.substringBeforeLast('-').trim()) ?: return null
        val iframe = document.getElementById(attr("href").removePrefix("#"))?.selectFirst("iframe") ?: return null
        val language = label.substringAfterLast('-')
        return Player(
            // Only the first iframe has a src, the others are loaded when picked
            url = iframe.absUrl("data-src").ifEmpty { iframe.absUrl("src") }.ifEmpty { return null },
            language = LANGUAGES.firstOrNull { (name) -> name in language }?.second.orEmpty(),
            server = server,
        )
    }

    // =============================== Videos ===============================

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }

    // Most of the extractors make blocking calls
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val playerUrl = hoster.hosterUrl.toHttpUrl()
        val url = getEmbedUrl(playerUrl) ?: return@withContext emptyList()
        when (Server.valueOf(hoster.internalData)) {
            Server.BYSE -> filemoonExtractor.videosFromUrl(url.toByseEmbedUrl(), "Byse - ", headers)
            Server.VIDARA -> vidaraExtractor.videosFromUrl(url.toString())
            // Each load of the embed picks one of its CDN hosts, and some of them don't always answer
            Server.OKHD -> okhdVideos(url, playerUrl).ifEmpty { okhdVideos(url, playerUrl) }
            Server.OKRU -> okruExtractor.videosFromUrl(url.toString())
            Server.DOOD -> doodExtractor.videosFromUrl(url.toString())
        }
    }

    /** The site's player, `https://mp4.nu/?h=…`, loads `r.php?h=…`, which redirects to the server's embed. */
    private suspend fun getEmbedUrl(playerUrl: HttpUrl): HttpUrl? {
        val redirectUrl = playerUrl.newBuilder().encodedPath("/r.php").build()
        val redirectHeaders = headers.newBuilder().set("Referer", playerUrl.toString()).build()
        return noRedirectClient.get(redirectUrl, redirectHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { response -> response.header("Location")?.let(redirectUrl::resolve) }
    }

    /** Okhd answers "Video Removed" unless its embed is opened from the site's player. */
    private suspend fun okhdVideos(url: HttpUrl, playerUrl: HttpUrl): List<Video> {
        val embedHeaders = headers.newBuilder().set("Referer", playerUrl.resolve("/")!!.toString()).build()
        return VidHideExtractor(client, embedHeaders).videosFromUrl(url.toString()) { "Okhd - $it" }
    }

    /** `/e/<id>`, without the file name the site appends. A download page, `/d/<id>`, has the same id. */
    private fun HttpUrl.toByseEmbedUrl(): String {
        val id = pathSegments.getOrNull(1)?.takeIf { pathSegments[0] in BYSE_PATHS } ?: return toString()
        return newBuilder().encodedPath("/e/").addPathSegment(id).build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        fun Video.quality() = QUALITY_REGEX.find(videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return sortedWith(
            compareByDescending<Video> { it.quality() == preferred }.thenByDescending { it.quality() },
        )
    }

    private enum class Server(val label: String, private val siteName: String = label) {
        BYSE("Byse"),
        VIDARA("Vidara"),
        OKHD("Okhd"),
        OKRU("Okru", siteName = "Ok"),
        DOOD("DoodStream"),
        ;

        companion object {
            fun fromSiteName(name: String): Server? = entries.firstOrNull { it.siteName.equals(name, ignoreCase = true) }
        }
    }

    // ============================= Preferences =============================

    /** Older versions saved DoodStream as "Doodstream", and had servers the site no longer uses. */
    private fun getPreferredServer(): String {
        val saved = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
        return SERVERS.firstOrNull { it.equals(saved, ignoreCase = true) } ?: PREF_SERVER_DEFAULT
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // The settings can only show a server that is in the list
        preferences.edit().putString(PREF_SERVER_KEY, getPreferredServer()).apply()

        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Preferred language",
            summary = "%s",
            entries = LANGUAGES.map { it.second },
            entryValues = LANGUAGES.map { it.second },
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
    }

    companion object {
        private const val SERIES_PATH = "series-1746289646"

        private const val EAGER_HOSTERS = 3

        private val BYSE_PATHS = listOf("e", "d")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGES = listOf(
            "Latino" to "[LAT]",
            "Subtitulado" to "[SUB]",
            "Castellano" to "[CAST]",
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = Server.BYSE.label
        private val SERVERS = Server.entries.map { it.label }

        private val NONCE_REGEX = Regex(""""content_nonce":"(\w+)"""")
        private val PUBLISHED_REGEX = Regex(""""datePublished":"([^"]+)"""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
    }
}
