package eu.kanade.tachiyomi.animeextension.all.hentaitorrent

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
import eu.kanade.tachiyomi.torrentutils.model.DeadTorrentException
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class HentaiTorrent :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    override val supportsLatest = false

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage(GET("$baseUrl/page/$page", headers))

    private suspend fun fetchAnimesPage(request: Request): AnimesPage = client.newCall(request).awaitSuccess().use { response ->
        val document = response.asJsoup()
        AnimesPage(
            animes = document.select(ANIME_SELECTOR).map(::animeFromElement),
            hasNextPage = document.selectFirst(NEXT_PAGE_SELECTOR) != null,
        )
    }

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        val link = element.selectFirst("a.overlay")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.text()
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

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
        return fetchAnimesPage(searchRequest(page, query, filters))
    }

    private fun searchAnimeByUrlParse(response: Response, path: String): AnimesPage {
        val document = response.asJsoup()
        val anime = animeDetailsParse(document).apply {
            url = path
            title = document.selectFirst("h1")?.text()?.takeIf { it.isNotEmpty() }
                ?: throw Exception("Anime title not found")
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

        val category = filters.firstInstanceOrNull<CategoriesList>()?.let { CATEGORIES[it.state].second }
        if (category.isNullOrEmpty()) return GET("$baseUrl/page/$page", headers)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("catalog")
            .addPathSegment(category)
            .addPathSegment("page")
            .addPathSegment(page.toString())
            .build()
        return GET(url, headers)
    }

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
        anime.description = document.selectFirst("div.article-content")?.html()
            ?.replace(BR_REGEX, "\n")
            ?.replace(TAG_REGEX, "")
            ?.let { Parser.unescapeEntities(it, false) }
            ?.lines()
            ?.joinToString("\n") { it.trim() }
            ?.trim()
        return anime
    }

    // ============================== Episodes ==============================
    private suspend fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val downloadPageUrl = document.selectFirst("div.download-container a.download-button")?.absUrl("href")
            ?.takeIf { it.isNotEmpty() } ?: throw Exception("No Torrent Found!")
        val downloadPage = client.newCall(GET(downloadPageUrl, headers)).awaitSuccess().use { it.asJsoup() }
        val torrentFileUrl = downloadPage.selectFirst("a.download-button")?.absUrl("href")
            ?.takeIf { it.isNotEmpty() } ?: throw Exception("No Torrent Found!")
        val extraTrackers = fetchTrackers()

        return withContext(Dispatchers.IO) {
            try {
                val torrent = TorrentUtils.getTorrentInfo(torrentFileUrl, "torrent")
                val torrentMagnetLink = "magnet:?xt=urn:btih:${torrent.hash}&dn=${torrent.hash}"
                val torrentTrackers = (extraTrackers + torrent.trackers)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("") { "&tr=${it.trim()}" }
                var episodeNumber = 1F
                torrent.files
                    .filter { it.path.substringAfterLast('.').lowercase(Locale.ROOT) in validVideoExtensions }
                    .map { file ->
                        SEpisode.create().apply {
                            name = if (preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)) {
                                file.path.split('/').last().trim()
                            } else {
                                file.path.trim().replace("[", "(").replace("]", ")").replace("/", "\uD83D\uDCC2 ")
                            }
                            url = "$torrentMagnetLink$torrentTrackers&index=${file.indexFile}"
                            episode_number = episodeNumber++
                            scanlator = convertBytesToReadable(file.size)
                        }
                    }.reversed()
            } catch (_: SocketTimeoutException) {
                throw Exception("Dead Torrent \uD83D\uDE35")
            } catch (_: DeadTorrentException) {
                throw Exception("Dead Torrent \uD83D\uDE35")
            }
        }
    }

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

    // Extra public trackers help find peers; the episode list must not depend on them.
    private suspend fun fetchTrackers(): List<String> = try {
        client.newCall(GET(TRACKERS_URL, headers)).awaitSuccess().use { it.body.string().lines() }
            .filter { it.isNotBlank() }
            .ifEmpty { FALLBACK_TRACKERS }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        FALLBACK_TRACKERS
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(Video(videoUrl = episode.url, videoTitle = episode.name)).toHosterList()

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = IS_FILENAME_KEY
            title = "Only display filename"
            setDefaultValue(IS_FILENAME_DEFAULT)
            summary = "Will not display the full path of the episode."
        }.also(screen::addPreference)
    }

    // =============================== Filters ==============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoriesList(),
    )

    private class CategoriesList : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray())

    companion object {
        private const val ANIME_SELECTOR = "div.image-container div.image-wrapper"
        private const val NEXT_PAGE_SELECTOR = "div.pagination a:contains(Next)"

        private const val TRACKERS_URL = "https://raw.githubusercontent.com/ngosang/trackerslist/refs/heads/master/trackers_all_http.txt"
        private val FALLBACK_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://explodie.org:6969/announce",
        )

        private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
        private val TAG_REGEX = Regex("<[^>]+>")

        // Name to catalog path segment; an empty segment lists every category.
        private val CATEGORIES = listOf(
            "Home" to "",
            "Cartoons" to "Cartoons",
            "2D video Hentai" to "2D video Hentai",
            "3D video Hentai" to "3D video Hentai",
            "Hentai DVD HD" to "Hentai DVD HD",
            "Main Subsection Hentai" to "Main Subsection Hentai",
        )

        private const val IS_FILENAME_KEY = "filename"
        private const val IS_FILENAME_DEFAULT = false
    }
}
