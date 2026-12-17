package eu.kanade.tachiyomi.animeextension.all.hentaitorrent

import android.annotation.SuppressLint
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.torrentutils.TorrentUtils
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Locale

@Source
abstract class HentaiTorrent :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    override val supportsLatest = false

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/catalog/Main%20Subsection%20Hentai/page/$page", headers).use { listParse(it.asJsoup()) }

    private fun listParse(document: Document): AnimesPage {
        val animeList = document.select("div.image-container div.image-wrapper")
            .map { animeFromElement(it) }
            .filterNot { isNonVideoTitle(it.title) }
        val hasNext = document.selectFirst("div.pagination a:contains(Next)") != null
        return AnimesPage(animeList, hasNext)
    }

    private fun isNonVideoTitle(title: String): Boolean {
        val lower = title.lowercase(Locale.ROOT)
        return lower.startsWith("[art]") ||
            lower.startsWith("[comic]") ||
            lower.startsWith("[manga]") ||
            lower.startsWith("[hcg]") ||
            lower.contains("[jpg]") ||
            lower.contains("[png]")
    }

    private fun animeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a.overlay").attr("href"))
        anime.title = element.select("a.overlay").text().trim()
        anime.thumbnail_url = element.select("img").attr("src")
        return anime
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host.removePrefix("www.") == baseUrl.toHttpUrl().host.removePrefix("www.")) {
            val path = url.encodedPath
            if (!path.endsWith(".html")) throw Exception("Unsupported url")
            val document = client.get(baseUrl + path, headers).use { it.asJsoup() }
            return searchAnimeByUrlParse(document, path)
        }
        return client.get(searchUrl(page, query, filters), headers).use { listParse(it.asJsoup()) }
    }

    private fun searchAnimeByUrlParse(document: Document, path: String): AnimesPage {
        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw Exception("Anime not found")
        val anime = animeDetailsParse(document).apply {
            this.url = path
            this.title = title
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

    private fun searchUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val cat = filters.firstNotNullOfOrNull { filter ->
            if (filter is CategoriesList) getCategory()[filter.state].id else null
        } ?: "Main%20Subsection%20Hentai"

        return if (query.isNotEmpty()) {
            "$baseUrl/s.php?search=$encodedQuery&page=$page"
        } else {
            if (cat == "0") {
                "$baseUrl/page/$page"
            } else {
                "$baseUrl/catalog/$cat/page/$page"
            }
        }
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.get(baseUrl + anime.url, headers, CacheControl.FORCE_NETWORK)
                .use { animeDetailsParse(it.asJsoup()) }
                .apply {
                    url = anime.url
                    title = anime.title
                    thumbnail_url = anime.thumbnail_url
                }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) episodeList(anime) else episodes,
    )

    private fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.description = document.select("div.article-content").html()
            .replace(Regex("<(?!br\\s*/?)[^>]+>"), "")
            .replace("<br>", "\n")
            .replace("<br/>", "\n")
        return anime
    }

    override fun getEpisodeUrl(episode: SEpisode): String = if (episode.url.startsWith("magnet:")) episode.url else baseUrl + episode.url

    // ============================== Episodes ==============================
    private suspend fun episodeList(anime: SAnime): List<SEpisode> {
        val document = client.get(baseUrl + anime.url, headers, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val downloadButtonUrl = document.select("div.download-container a.download-button").attr("href")
        val downloadPage = client.get("$baseUrl$downloadButtonUrl", headers).use { it.asJsoup() }
        val torrentFileUrl = downloadPage.select("a.download-button").attr("href")

        if (torrentFileUrl.isEmpty()) throw Exception("No Torrent Found!")

        return try {
            val torrent = withContext(Dispatchers.IO) { TorrentUtils.getTorrentInfo(torrentFileUrl, "torrent") }
            val torrentMagnetLink = "magnet:?xt=urn:btih:${torrent.hash}&dn=${torrent.hash}"
            var torrentTrackers = fetchTrackers().split("\n").filter { it.isNotBlank() }.joinToString("&tr=", "&tr=")
            torrentTrackers += torrent.trackers.filter { it.isNotBlank() }.joinToString("&tr=", "&tr=")

            val validFiles = torrent.files
                .filter { file ->
                    val ext = file.path.substringAfterLast('.').lowercase(Locale.ROOT)
                    ext in validVideoExtensions && ext !in invalidExtensions
                }

            if (validFiles.isEmpty()) throw Exception("No playable video found in this torrent")

            var episodeNumber = 1F
            validFiles.map { file ->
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
        } catch (e: Exception) {
            if (e is SocketTimeoutException) {
                throw Exception("Dead Torrent \uD83D\uDE35")
            }
            throw e
        }
    }

    private val validVideoExtensions = setOf("mp4", "mov", "avi", "wmv", "mkv", "flv", "mpeg", "mpg", "mts", "vob", "ts", "m2ts")
    private val invalidExtensions = setOf("png", "jpg", "jpeg", "webp", "jxl", "avif", "gif", "bmp", "svg", "webm", "ico", "exe", "apk", "zip", "rar", "7z", "txt", "nfo", "url")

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

    private suspend fun fetchTrackers(): String = try {
        client.get("https://raw.githubusercontent.com/ngosang/trackerslist/refs/heads/master/trackers_all_http.txt", Headers.headersOf())
            .use { it.body.string() }.trim()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        FALLBACK_TRACKERS
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterName = "Torrent",
            videoList = listOf(
                Video(
                    videoUrl = episode.url,
                    videoTitle = episode.name,
                ),
            ),
        ),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = IS_FILENAME_KEY
            title = "Only display filename"
            setDefaultValue(IS_FILENAME_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
            summary = "Will note display full path of episode."
        }.also(screen::addPreference)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoriesList(categoryName),
    )

    private data class Category(val name: String, val id: String?)
    private class CategoriesList(category: Array<String>) : AnimeFilter.Select<String>("category", category)
    private val categoryName = getCategory().map {
        it.name
    }.toTypedArray()
    private fun getCategory(): List<Category> = listOf(
        Category("Main Subsection Hentai", "Main%20Subsection%20Hentai"),
        Category("2D video Hentai", "2D%20video%20Hentai"),
        Category("3D video Hentai", "3D%20video%20Hentai"),
        Category("Hentai DVD HD", "Hentai%20DVD%20HD"),
        Category("Cartoons", "Cartoons"),
        Category("Home (All)", "0"),
    )

    companion object {
        private const val IS_FILENAME_KEY = "filename"
        private const val IS_FILENAME_DEFAULT = false

        private const val FALLBACK_TRACKERS = "udp://tracker.opentrackr.org:1337/announce\nudp://open.stealth.si:80/announce\nudp://tracker.torrent.eu.org:451/announce\nudp://explodie.org:6969/announce"
    }
}
