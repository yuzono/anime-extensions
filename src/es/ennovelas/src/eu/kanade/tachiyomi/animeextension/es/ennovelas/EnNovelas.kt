package eu.kanade.tachiyomi.animeextension.es.ennovelas

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vkextractor.VkExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.autoUnpacker
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class EnNovelas :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(
        baseUrl.toHttpUrl().newBuilder().addPathSegment("series").addPage(page).build(),
    )

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.let { return searchByUrl(it) }

        val taxonomies = listOfNotNull(
            filters.firstInstanceOrNull<GenreFilter>(),
            filters.firstInstanceOrNull<YearFilter>(),
            filters.firstInstanceOrNull<CountryFilter>(),
        ).mapNotNull { it.toQueryParameter() }
        val title = query.trim()
        if (title.isEmpty() && taxonomies.isEmpty()) return getPopularAnime(page)

        // A plain search lists episodes; post_type keeps it to series. The site redirects
        // "?s=<query>" to "/search/<query>/" without the other parameters, but not an empty "?s=".
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (title.isNotEmpty()) addPathSegment("search").addPathSegment(title)
            addPage(page)
            if (title.isEmpty()) addQueryParameter("s", "")
            addQueryParameter("post_type", "series")
            taxonomies.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        return animesPage(url)
    }

    private suspend fun searchByUrl(url: HttpUrl): AnimesPage {
        val segments = url.pathSegments.filter(String::isNotEmpty)
        if (url.host != baseUrl.toHttpUrl().host || segments.size != 2 || segments[0] != "series") {
            return AnimesPage(emptyList(), false)
        }
        val anime = SAnime.create().apply { this.url = "/series/${segments[1]}/" }
        val details = animeDetailsParse(client.get(getAnimeUrl(anime)).useAsJsoup())
            .apply { this.url = anime.url }
        return AnimesPage(listOf(details), false)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private fun HttpUrl.Builder.addPage(page: Int) = apply {
        if (page > 1) addPathSegment("page").addPathSegment(page.toString())
        addPathSegment("")
    }

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(".block-post > a[href*=/series/]").map(::animeFromElement)
        val hasNextPage = document.selectFirst(".pagination .current ~ a") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.attr("title").ifEmpty { element.selectFirst(".title")!!.text() }
        // Listings use "background-image:url(...)", search results a plain URL.
        thumbnail_url = element.selectFirst("[data-img]")?.attr("data-img")
            ?.substringAfter("url(")
            ?.substringBefore(")")
            ?.takeIf(String::isNotEmpty)
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val info = document.selectFirst(".singleSeries")!!
        title = info.selectFirst("h1[itemprop=name]")!!.text()
        thumbnail_url = info.selectFirst(".poster img")?.absUrl("src")
        genre = info.meta("Genero")
        author = info.meta("Writer")
        artist = info.meta("Actores")
        status = when (info.meta("Status")?.lowercase()) {
            null -> SAnime.UNKNOWN
            "finished" -> SAnime.COMPLETED
            "continuous" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            info.selectFirst("h3.story")?.text()?.takeIf(String::isNotEmpty)?.let(::append)
            val extra = listOf("Año", "País", "Idioma", "Categorías").mapNotNull { label ->
                info.meta(label)?.let { "$label: $it" }
            }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        initialized = true
    }

    private fun Element.meta(label: String): String? = select(".getMeta:has(> label:contains($label)) > span")
        .map { it.text() }
        .filter(String::isNotEmpty)
        .joinToString()
        .takeIf(String::isNotEmpty)

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        val seasons = document.select(".listSeasons li[data-season]").reversed()
        if (seasons.isEmpty()) {
            return document.select(EPISODE_SELECTOR).map { episodeFromElement(it, null) }.reversed()
        }

        val ajaxHeaders = headers.newBuilder()
            .set("Referer", document.location())
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val ajaxUrl = "$baseUrl/wp-content/themes/vo2023/temp/ajax/seasons.php".toHttpUrl()
        return seasons.flatMap { season ->
            val number = season.text().filter(Char::isDigit).ifEmpty { null }
            val elements = if (season.hasClass("active")) {
                document.select(EPISODE_SELECTOR)
            } else {
                val url = ajaxUrl.newBuilder().addQueryParameter("seriesID", season.attr("data-season")).build()
                Jsoup.parseBodyFragment(client.get(url, ajaxHeaders).bodyString(), baseUrl).select(EPISODE_SELECTOR)
            }
            elements.map { episodeFromElement(it, number) }
        }.onEachIndexed { index, episode -> episode.episode_number = (index + 1).toFloat() }
            .reversed()
    }

    private fun episodeFromElement(element: Element, season: String?) = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val number = element.selectFirst("span")?.text().orEmpty()
        name = listOfNotNull(season?.let { "Temporada $it" }, "Capítulo $number").joinToString(" - ")
        episode_number = number.toFloatOrNull() ?: 0F
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val watchUrl = document.selectFirst("#btnServers a#btnWatch")?.absUrl("href")
            ?.takeIf(String::isNotEmpty)
            ?: return emptyList()

        // Some Uqload links repeat the "embed-" prefix, and that URL is a 404.
        val urls = (decodeServers(watchUrl) ?: fetchServers(watchUrl)).map { it.replace("/embed-embed-", "/embed-") }
        val servers = urls.mapNotNull { url ->
            Server.fromUrl(url)?.let { it to url }
        }.distinctBy { it.second }
        val counts = servers.groupingBy { it.first }.eachCount()
        val seen = mutableMapOf<Server, Int>()

        return servers.map { (server, url) ->
            val index = seen.getOrElse(server) { 0 } + 1
            seen[server] = index
            Hoster(
                hosterUrl = url,
                hosterName = if (counts.getValue(server) > 1) "${server.label} $index" else server.label,
                internalData = server.key,
            )
        }
    }

    // The watch link carries the servers as base64 JSON, the same ones its page lists.
    private fun decodeServers(watchUrl: String): List<String>? = runCatching {
        val post = watchUrl.substringAfter("post=", "").substringBefore('&')
            .replace("%3D", "=", ignoreCase = true)
            .takeIf(String::isNotEmpty)
            ?: return null
        String(Base64.decode(post, Base64.DEFAULT)).parseAs<Map<String, String>>().values.map(String::trim)
    }.getOrNull()

    private suspend fun fetchServers(watchUrl: String): List<String> {
        val pageHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        return client.get(watchUrl, pageHeaders).useAsJsoup()
            .select(".serversList li[data-server]")
            .mapNotNull { Jsoup.parseBodyFragment(it.attr("data-server")).selectFirst("iframe")?.attr("src") }
            .map(String::trim)
    }

    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.fromKey(hoster.internalData)) {
            Server.VK -> vkExtractor.videosFromUrl(url, "VK - ")
            Server.UQLOAD -> uqloadExtractor.videosFromUrl(url)
            Server.VIDSPEED -> vidspeedVideos(url)
            null -> emptyList()
        }
    }

    private suspend fun vidspeedVideos(url: String): List<Video> {
        val script = client.get(url).useAsJsoup()
            .select("script")
            .firstOrNull { it.data().contains("eval(function(p,a,c,k,e,d)") }
            ?.data()
            ?.let(::autoUnpacker)
            ?: return emptyList()
        val playlist = VIDSPEED_SOURCE_REGEX.find(script)?.groupValues?.get(1) ?: return emptyList()
        return playlistUtils.extractFromHls(
            playlist,
            referer = url,
            videoNameGen = { "Vidspeed - $it" },
        )
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.internalData == server }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    private enum class Server(val key: String, val label: String, val host: String) {
        UQLOAD("uqload", "Uqload", "uqload"),
        VK("vk", "VK", "vk.com"),
        VIDSPEED("vidspeed", "Vidspeed", "vidspeed"),
        ;

        companion object {
            fun fromUrl(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                return entries.firstOrNull { it.host in host }
            }

            fun fromKey(key: String): Server? = entries.firstOrNull { it.key == key }
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Servidor preferido"
            entries = Server.entries.map { it.label }.toTypedArray()
            entryValues = Server.entries.map { it.key }.toTypedArray()
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Calidad preferida"
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val EPISODE_SELECTOR = "a.epNum[href]"
        private val VIDSPEED_SOURCE_REGEX = Regex("""file\s*:\s*"([^"]+\.m3u8[^"]*)"""")

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "uqload"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
