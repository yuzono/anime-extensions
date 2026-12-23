package eu.kanade.tachiyomi.animeextension.hi.tooniboy

import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.torofilm.ToroFilm
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class Tooniboy : ToroFilm() {

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing(seriesUrl(page), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // Urls are handled by the theme
        if (query.toHttpUrlOrNull() != null) return super.getSearchAnime(page, query, filters)

        val type = TYPES[filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0].second
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("s")
                .addQueryParameter("q", query.trim())
                .addQueryParameter("type", type)
                .addQueryParameter("page", page.toString())
                .build()
            return listing(url, page)
        }

        val category = CATEGORIES[filters.firstInstanceOrNull<CategoryFilter>()?.state ?: 0].second
            .ifEmpty {
                // The /movies/ archive answers 500, the movies category lists them instead
                if (type == "movies") "movies" else return getPopularAnime(page)
            }
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("category")
            .addPathSegment(category)
            .addQueryParameter("type", type)
            .addQueryParameter("page", page.toString())
            .build()
        return listing(url, page)
    }

    private fun seriesUrl(page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments("series/page/$page")
        .build()

    // A page past the last one shows the last page again, so only a link to the next page counts
    private suspend fun listing(url: HttpUrl, page: Int): AnimesPage {
        val document = client.get(url, docHeaders).useAsJsoup()
        val hasNextPage = document.select(".pagination a[href]").any { pageOf(it.absUrl("href")) == page + 1 }
        return AnimesPage(animesFromDocument(document), hasNextPage)
    }

    private fun pageOf(url: String): Int? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val segments = httpUrl.pathSegments
        val pageIndex = segments.indexOf("page")
        return httpUrl.queryParameter("page")?.toIntOrNull()
            ?: segments.getOrNull(pageIndex + 1)?.takeIf { pageIndex >= 0 }?.toIntOrNull()
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the category"),
        TypeFilter(),
        CategoryFilter(),
    )

    private class TypeFilter : AnimeFilter.Select<String>("Type", TYPES.map { it.first }.toTypedArray())

    private class CategoryFilter : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray())

    // =============================== Details ==============================

    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.getElementsByAttributeValue("alt", "Image $title").firstOrNull()?.imageUrl()
        genre = document.select(".entry-meta .genres a").map { it.text() }
            .filter(String::isNotEmpty).distinct().joinToString().ifEmpty { null }
        status = if (document.location().contains("/movies/")) SAnime.COMPLETED else SAnime.UNKNOWN
        description = document.selectFirst("div.description")?.let { element ->
            // The overview is a paragraph or bare text, followed by "Label: value" paragraphs
            val (info, text) = element.select("p").partition { it.selectFirst("span") != null }
            val overview = (listOf(element.ownText()) + text.map { it.text() }).filter(String::isNotEmpty)
            (listOf(overview.joinToString("\n\n")) + info.joinToString("\n") { it.text() })
                .filter(String::isNotEmpty).joinToString("\n\n").ifEmpty { null }
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    // Each season is its own page, listed by the season buttons
    override suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val host = document.location().toHttpUrlOrNull()?.host
        val seasons = document.select("a.season-btn[data-url]").map { it.absUrl("data-url") }
            .filter { it.toHttpUrlOrNull()?.host == host }.distinct()
        if (anime.url.startsWith("/movies/") || seasons.isEmpty()) return super.episodeListParse(document, anime)

        return seasons.parallelFlatMap { client.get(it, docHeaders, CacheControl.FORCE_NETWORK).useAsJsoup().let(::episodesFromDocument) }
            .distinctBy { it.url }
            .sortedWith(compareByDescending<SEpisode> { seasonOf(it) }.thenByDescending { it.episode_number })
    }

    // ============================ Video Links =============================

    override fun isSupportedEmbed(url: String): Boolean {
        if (super.isSupportedEmbed(url)) return true
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return "voe" in host || "vidara" in host || STREAMRUBY_HOSTS.any { it in host }
    }

    override suspend fun extraVideosFromUrl(url: String, prefix: String): List<Video> {
        val host = url.toHttpUrl().host
        return when {
            "voe" in host -> withContext(Dispatchers.IO) { voeExtractor.videosFromUrl(url, prefix.removeSuffix(" - ")) }
            "vidara" in host -> vidaraExtractor.videosFromUrl(url) { quality -> "$prefix$quality" }
            STREAMRUBY_HOSTS.any { it in host } -> streamRubyVideos(url, prefix)
            else -> emptyList()
        }
    }

    // The embed page only posts its file code to /dl, which answers with the player and its playlist
    private suspend fun streamRubyVideos(url: String, prefix: String): List<Video> {
        // The embed host redirects to the player's current domain
        val embedUrl = client.get(url, docHeaders, ensureSuccess = false).use { it.request.url }
        val code = embedUrl.pathSegments.last().removeSuffix(".html").substringAfterLast('-')
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val body = FormBody.Builder()
            .add("op", "embed")
            .add("file_code", code)
            .add("auto", "1")
            .add("referer", "$baseUrl/")
            .build()
        val postHeaders = docHeaders.newBuilder()
            .set("Referer", embedUrl.toString())
            .set("Origin", origin)
            .build()
        val playlistUrl = client.post("$origin/dl", postHeaders, body).bodyString()
            .let { STREAMRUBY_SOURCE_REGEX.find(it) }?.groupValues?.get(1)
            ?: return emptyList()
        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(playlistUrl, referer = "$origin/", videoNameGen = { quality -> "$prefix$quality" })
        }
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    companion object {
        private val STREAMRUBY_HOSTS = listOf("rubystm", "rubyvid", "streamruby", "nuvorel")
        private val STREAMRUBY_SOURCE_REGEX = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*"([^"]+)"""")

        private val TYPES = listOf(
            "All" to "all",
            "Series" to "series",
            "Movies" to "movies",
        )

        private val CATEGORIES = listOf(
            "<Select>" to "",
            "Anime" to "anime",
            "Anime Series" to "anime-series",
            "Anime Movies" to "anime-movies",
            "Animation & Cartoon" to "cartoon",
            "Movies" to "movies",
            // Languages
            "Hindi" to "hindi",
            "Fan Hindi" to "fan-hindi",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
            "Malayalam" to "malyalam",
            "Kannada" to "kannada",
            "Bengali" to "bengali",
            "Marathi" to "marathi",
            "English" to "english",
            "Japanese" to "japaneses",
            "Korean" to "korean",
            "Chinese" to "chinese",
            // Genres
            "Action" to "action",
            "Action & Adventure" to "action-&-adventure",
            "Adventure" to "adventure",
            "Animation" to "animation",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Drama" to "drama",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "Horror" to "horror",
            "Kids" to "kids",
            "Martial Arts" to "martial-art",
            "Mystery" to "mystery",
            "Romance" to "romance",
            "Sci-Fi" to "sci-fi",
            "Sci-Fi & Fantasy" to "sci-fi-fantasy",
            "Superhero" to "superhero",
            "Thriller" to "thriller",
            "War" to "war",
            // Networks
            "Cartoon Network" to "cartoon-network",
            "Crunchyroll" to "crunchyroll",
            "Disney" to "disney",
            "ETV Bal Bharti" to "etv-bal-bharti",
            "Hungama" to "hungama",
            "Kids Zone Plus" to "kinds-zone-pluse",
            "Netflix" to "netflix",
            "Nickelodeon" to "nickelodean",
            "Sony Yay" to "sony-yay",
        )
    }
}
