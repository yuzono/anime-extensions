package eu.kanade.tachiyomi.animeextension.all.ptorrent

import android.annotation.SuppressLint
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.torrentutils.TorrentUtils
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Locale

@Source
abstract class PTorrent :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    override val supportsLatest = false

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/page/$page", headers)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularAnimeSelector(): String = "div.image-container div.image-wrapper"

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        val link = element.selectFirst("a.overlay")!!
        anime.setUrlWithoutDomain(link.absUrl("href"))
        anime.title = link.text()
        anime.thumbnail_url = element.selectFirst("img")?.absUrl("src")

        return anime
    }

    private fun popularAnimeNextPageSelector(): String = "div.pagination a:contains(Next)"

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, fromElement: (Element) -> SAnime) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host.removePrefix("www.") == baseUrl.toHttpUrl().host.removePrefix("www.")) {
            val path = url.encodedPath
            if (!path.endsWith(".html")) throw Exception("Unsupported url")
            return client.newCall(GET(baseUrl + path, headers))
                .awaitSuccess()
                .use { searchAnimeByUrlParse(it, path) }
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
            response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
        }
    }

    private fun searchAnimeByUrlParse(response: Response, path: String): AnimesPage {
        val document = response.asJsoup()
        val anime = animeDetailsParse(document).apply {
            url = path
            title = document.selectFirst("h1")!!.text()
            thumbnail_url = document.selectFirst("div.categories ~ img")?.absUrl("src")?.toListingThumbnail()
        }
        return AnimesPage(listOf(anime), false)
    }

    // ".../pic/<yyyymm>/<dd>/<name>.<ext>" -> the listing's "$baseUrl/mini/<yyyymm>/<name>-500.<ext>"
    private fun String.toListingThumbnail(): String {
        val segments = toHttpUrlOrNull()?.pathSegments ?: return this
        if (segments.size != 4 || segments[0] != "pic" || '.' !in segments[3]) return this
        val file = segments[3]
        return "$baseUrl/mini/${segments[1]}/${file.substringBeforeLast('.')}-500.${file.substringAfterLast('.')}"
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotEmpty()) {
            val url = "$baseUrl/s.php".toHttpUrl().newBuilder()
                .addQueryParameter("search", query)
                .addQueryParameter("page", page.toString())
                .build()
            return GET(url, headers)
        }

        val category = filters.firstInstanceOrNull<CategoriesList>()?.let { getCategory()[it.state].id }
        return if (category == null) {
            GET("$baseUrl/page/$page", headers)
        } else {
            GET("$baseUrl/catalog/$category/page/$page", headers)
        }
    }

    private fun searchAnimeSelector() = popularAnimeSelector()

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedAnime = animeDetailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.description = document.select("div.article-content").html().replace(Regex("<(?!br\\s*/?)[^>]+>"), "").replace("<br>", "\n").replace("<br/>", "\n")
        return anime
    }

    // ============================== Episodes ==============================
    private suspend fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val downloadPageUrl = document.selectFirst("div.download-container a.download-button")?.hrefOrNull()
            ?: throw Exception("No Torrent Found!")
        val downloadPage = client.get(downloadPageUrl).use { it.asJsoup() }
        val torrentFileUrl = downloadPage.selectFirst("a.download-button")?.hrefOrNull()
            ?: throw Exception("No Torrent Found!")

        val torrent = try {
            withContext(Dispatchers.IO) { TorrentUtils.getTorrentInfo(torrentFileUrl, "torrent") }
        } catch (_: SocketTimeoutException) {
            throw Exception("Dead Torrent \uD83D\uDE35")
        }
        val torrentMagnetLink = "magnet:?xt=urn:btih:${torrent.hash}&dn=${torrent.hash}"
        val torrentTrackers = (fetchTrackers() + torrent.trackers.filter { it.isNotBlank() })
            .distinct()
            .joinToString("") { "&tr=" + URLEncoder.encode(it, "UTF-8") }
        val fileNameOnly = preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)
        var episodeNumber = 1F
        return torrent.files
            .filter { it.path.substringAfterLast('.').lowercase(Locale.ROOT) in validVideoExtensions }
            .map { file ->
                SEpisode.create().apply {
                    name = if (fileNameOnly) {
                        file.path.substringAfterLast('/').trim()
                    } else {
                        file.path.trim().replace("[", "(").replace("]", ")").replace("/", "\uD83D\uDCC2 ")
                    }
                    url = "$torrentMagnetLink$torrentTrackers&index=${file.indexFile}"
                    episode_number = episodeNumber++
                    scanlator = convertBytesToReadable(file.size)
                }
            }.reversed()
    }

    // absUrl resolves an empty href to the page itself
    private fun Element.hrefOrNull(): String? = attr("href").takeIf { it.isNotBlank() }?.let { absUrl("href") }

    private val validVideoExtensions = setOf("mp4", "mov", "avi", "wmv", "mkv", "flv", "webm", "mpeg", "mpg", "mts", "vob", "ts")

    @SuppressLint("DefaultLocale")
    private fun convertBytesToReadable(bytes: Long): String {
        val kilobytes = bytes / 1024.0
        val megabytes = kilobytes / 1024.0
        val gigabytes = megabytes / 1024.0

        return when {
            gigabytes >= 1 -> String.format("%.2f GB", gigabytes)
            megabytes >= 1 -> String.format("%.2f MB", megabytes)
            else -> String.format("%.2f KB", kilobytes)
        }
    }

    // The tracker list only adds peers: the torrent's own trackers still work without it.
    private suspend fun fetchTrackers(): List<String> = try {
        client.get(TRACKERS_URL, Headers.headersOf()).bodyString().lines().filter { it.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(Video(videoUrl = episode.url, videoTitle = episode.name)).toHosterList()

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = IS_FILENAME_KEY
            title = "Only display filename"
            setDefaultValue(IS_FILENAME_DEFAULT)
            summary = "Will not display full path of episode."
        }.also(screen::addPreference)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoriesList(categoryName),
    )

    private data class Category(val name: String, val id: String?)
    private class CategoriesList(category: Array<String>) : AnimeFilter.Select<String>("Category", category)
    private val categoryName = getCategory().map {
        it.name
    }.toTypedArray()
    private fun getCategory(): List<Category> = listOf(
        Category("Home", null),
        Category("3D and VR Movies", "3D%20and%20VR%20Movies"),
        Category("Adult Anime and Game", "Adult%20Anime%20and%20Game"),
        Category("Anime", "Anime"),
        Category("BDSM", "BDSM"),
        Category("Bisexual", "Bisexual"),
        Category("Bukkake", "Bukkake"),
        Category("Chinese Movie", "Chinese%20Movie"),
        Category("Erotic Picture Gallery", "Erotic%20Picture%20Gallery"),
        Category("Erotic Softcore Movies", "Erotic%20Softcore%20Movies"),
        Category("Femdom and Strapon", "Femdom%20and%20Strapon"),
        Category("Fetish", "Fetish"),
        Category("Fisting and Dildo", "Fisting%20and%20Dildo"),
        Category("Game", "Game"),
        Category("Japanese Movie", "Japanese%20Movie"),
        Category("Peeing", "Peeing"),
        Category("Porn Movies", "Porn%20Movies"),
        Category("Pregnant", "Pregnant"),
        Category("Special Porn Movies", "Special%20Porn%20Movies"),
        Category("Transsexual", "Transsexual"),
        Category("Voyeur", "Voyeur"),
    )

    companion object {
        private const val IS_FILENAME_KEY = "filename"
        private const val IS_FILENAME_DEFAULT = false
        private const val TRACKERS_URL = "https://raw.githubusercontent.com/ngosang/trackerslist/refs/heads/master/trackers_all_http.txt"
    }
}
