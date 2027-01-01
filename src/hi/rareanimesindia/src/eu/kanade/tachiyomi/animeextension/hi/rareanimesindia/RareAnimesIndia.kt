package eu.kanade.tachiyomi.animeextension.hi.rareanimesindia

import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import java.util.Base64

/**
 * Posts link a "WatchMultiQuality" page on the site's link host, which lists the episodes. Each
 * episode redirects to an Argon (JuicyCodes) player, whose config is decoded for its HLS stream.
 */
@Source
abstract class RareAnimesIndia : AniSource() {

    override val supportsLatest = false

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("$baseUrl/category/hindi-dub/page/$page/")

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
        val category = CATEGORIES[filters.firstInstanceOrNull<CategoryFilter>()?.state ?: 0].second
        return listing("$baseUrl/category/$category/page/$page/")
    }

    private suspend fun listing(url: String): AnimesPage {
        val response = client.get(url, ensureSuccess = false)
        // Past the last page the site answers 404
        if (response.code == 404) return response.close().let { AnimesPage(emptyList(), false) }
        if (!response.isSuccessful) throw Exception("HTTP error ${response.code}").also { response.close() }
        val document = response.useAsJsoup()
        val animes = document.select("article.post").mapNotNull { article ->
            val link = article.selectFirst(".entry-title a[href]") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text().ifEmpty { return@mapNotNull null }
                thumbnail_url = article.selectFirst("img")?.absUrl("src")
            }
        }
        val next = document.selectFirst("a.next, a[href*=/page/${pageOf(url) + 1}/]") != null
        return AnimesPage(animes, next)
    }

    private fun pageOf(url: String): Int = PAGE_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("The category only applies without search text"),
        CategoryFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray())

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
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        description = document.selectFirst("meta[property=og:description]")?.attr("content")?.ifEmpty { null }
        genre = document.select("a[rel=category tag]").joinToString { it.text() }.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    // Episodes are on archive pages the post links to, or listed in the post itself
    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        val pages = document.select("div.entry-content a[href*=/archives/]").map { it.absUrl("href") }.distinct()
        val archived = pages.parallelFlatMap { page ->
            client.get(page).useAsJsoup().select("a[href*=/zipper/]").map { link ->
                val name = link.text()
                SEpisode.create().apply {
                    url = link.absUrl("href")
                    this.name = name
                    episode_number = EPISODE_REGEX.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: 0F
                }
            }
        }.filter { it.name.isNotEmpty() && "zip" !in it.name.lowercase() }
        return (archived.ifEmpty { inlineEpisodes(document) })
            .distinctBy { it.url }
            .reversed()
    }

    /**
     * An "Episode NN – Title" line, then one line per audio with the streaming player's link
     * (the others are file hosts).
     */
    private fun inlineEpisodes(document: Document): List<SEpisode> {
        var label: String? = null
        return document.select("div.entry-content p").mapNotNull { paragraph ->
            val text = paragraph.text()
            if (paragraph.selectFirst("a") == null) {
                if (INLINE_EPISODE_REGEX.containsMatchIn(text)) label = text
                return@mapNotNull null
            }
            val episode = label ?: return@mapNotNull null
            val link = paragraph.select("a[href*=/zipper/]").firstOrNull { WATCH_LINK_REGEX.containsMatchIn(it.text()) }
                ?: return@mapNotNull null
            val audio = text.substringBefore('–').substringBefore('[').trim()
            SEpisode.create().apply {
                url = link.absUrl("href")
                name = if (audio.isEmpty()) episode else "$episode ($audio)"
                episode_number = INLINE_EPISODE_REGEX.find(episode)?.groupValues?.get(1)?.toFloatOrNull() ?: 0F
            }
        }
    }

    override fun getEpisodeUrl(episode: SEpisode) = episode.url

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // The episode link redirects to the stream page, which carries the player code
        val location = noRedirectClient.get(episode.url, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.header("Location") } ?: return emptyList()
        val code = episode.url.toHttpUrl().resolve(location)?.queryParameter("url") ?: return emptyList()
        return listOf(Hoster(hosterUrl = "$ARGON_URL/embed/$code", hosterName = "Argon", internalData = code))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val embedHeaders = argonHeaders.newBuilder().set("Referer", LINK_HOST).build()
        val html = client.get("$ARGON_URL/embed/${hoster.internalData}", embedHeaders, CacheControl.FORCE_NETWORK).bodyString()
        val config = decodeJuicyCodes(html) ?: return emptyList()
        val playlist = FILE_REGEX.find(config)?.groupValues?.get(1)?.replace("\\/", "/") ?: return emptyList()
        val streamHeaders = argonHeaders.newBuilder()
            .set("Origin", ARGON_URL)
            .set("Referer", "$ARGON_URL/")
            .build()
        return playlistUtils.extractFromHls(
            playlist,
            referer = "$ARGON_URL/",
            masterHeaders = streamHeaders,
            videoHeaders = streamHeaders,
            videoNameGen = { "Argon - $it" },
        )
    }

    // The stream host rejects requests without an Accept-Language header
    private val argonHeaders: Headers get() = headers.newBuilder().set("Accept-Language", "en-US,en;q=0.9").build()

    /**
     * Decodes the `_juicycodes(...)` call of the player page: base64 of symbol digits, read in groups
     * of four as character codes, shifted by the offset spelled by the last three characters.
     */
    private fun decodeJuicyCodes(html: String): String? {
        val start = html.indexOf("_juicycodes(").takeIf { it >= 0 } ?: return null
        val end = html.indexOf(");", start).takeIf { it >= 0 } ?: return null
        val payload = QUOTED_REGEX.findAll(html.substring(start, end)).joinToString("") { it.groupValues[1] }
        if (payload.length < 8) return null
        val offset = payload.takeLast(3).map { it - 'd' }.joinToString("").toIntOrNull() ?: return null
        val body = payload.dropLast(3).replace('_', '+').replace('-', '/')
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        val digits = String(Base64.getDecoder().decode(body), Charsets.ISO_8859_1)
            .map { SYMBOLS.indexOf(it).takeIf { index -> index >= 0 } ?: return null }
            .joinToString("")
        return digits.chunked(4).filter { it.length == 4 }
            .map { ((it.toInt() % 1000) - offset).toChar() }
            .joinToString("")
    }

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    companion object {
        private const val ARGON_URL = "https://argon.razorshell.space"
        private const val LINK_HOST = "https://animetoonhindi.com/"
        private const val SYMBOLS = "`%-+*$!_^="
        private val QUOTED_REGEX = Regex(""""([^"]*)"""")
        private val FILE_REGEX = Regex(""""file"\s*:\s*"([^"]*\.m3u8[^"]*)"""")

        // Both spellings are used
        private val WATCH_LINK_REGEX = Regex("""WatchMulti?Quality""", RegexOption.IGNORE_CASE)
        private val INLINE_EPISODE_REGEX = Regex("""^\s*Episode\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val EPISODE_REGEX = Regex("""(?i)E(\d+)\s*$""")
        private val PAGE_REGEX = Regex("""/page/(\d+)/""")

        private val CATEGORIES = listOf(
            "Hindi Dub" to "hindi-dub",
            "Cartoon Network" to "cartoon-network",
            "Disney XD" to "disney-xd",
            "Hungama" to "hungama",
            "Marvel HQ" to "marvel-hq",
            "Pokemon" to "pokemon",
        )
    }
}
