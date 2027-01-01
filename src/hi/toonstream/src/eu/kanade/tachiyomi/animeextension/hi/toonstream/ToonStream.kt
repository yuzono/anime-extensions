package eu.kanade.tachiyomi.animeextension.hi.toonstream

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.torofilm.ToroFilm
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.useAsJsoup
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.io.IOException

@Source
abstract class ToonStream : ToroFilm() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::accessGateInterceptor)

    /**
     * Episode pages redirect to `/access` until the site's 24-hour access cookie is set. The site
     * sets it with this request once its ad page is done, so it is sent here and the page reloaded.
     */
    private fun accessGateInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val url = response.request.url
        if (request.method != "GET" || url.encodedPath != "/access" || url.host != baseUrl.toHttpUrl().host) return response
        response.close()

        val verifyHeaders = headers.newBuilder()
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/access")
            .build()
        val verify = Request.Builder()
            .url("$baseUrl/api/access/ads/verify")
            .headers(verifyHeaders)
            .post(FormBody.Builder().add("returnTo", "/").build())
            .build()
        chain.proceed(verify).close()

        val retried = chain.proceed(request)
        if (retried.request.url.encodedPath == "/access") {
            retried.close()
            throw IOException("Could not pass the site's access page; open the episode in WebView once")
        }
        return retried
    }

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("$baseUrl/series/page/$page", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.toHttpUrlOrNull() != null) return super.getSearchAnime(page, query, filters)
        val url = if (query.isNotBlank()) {
            baseUrl.toHttpUrl().newBuilder().addPathSegment("s").addQueryParameter("q", query.trim())
        } else {
            val category = CATEGORIES[filters.firstInstanceOrNull<CategoryFilter>()?.state ?: 0].second
            if (category.isEmpty()) return getPopularAnime(page)
            baseUrl.toHttpUrl().newBuilder().addPathSegment("category").addPathSegment(category)
        }
        return listing(url.addQueryParameter("type", "all").addQueryParameter("page", page.toString()).build().toString(), page)
    }

    private suspend fun listing(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val next = page + 1
        val hasNext = document.selectFirst("a[href*=page=$next], a[href$=/page/$next]") != null
        return AnimesPage(animesFromDocument(document), hasNext)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("The category only applies without search text"),
        CategoryFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray())

    // ============================== Episodes ==============================

    // Each season is its own page, listed by the season buttons
    override suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val seasons = document.select("a.season-btn[data-url]").map { it.absUrl("data-url") }.filter(String::isNotEmpty).distinct()
        if (anime.url.startsWith("/movies/") || seasons.isEmpty()) return super.episodeListParse(document, anime)

        return seasons.parallelFlatMap { client.get(it).useAsJsoup().let(::episodesFromDocument) }
            .distinctBy { it.url }
            .sortedWith(compareByDescending<SEpisode> { seasonOf(it) }.thenByDescending { it.episode_number })
    }

    companion object {

        private val CATEGORIES = listOf(
            "<Select>" to "",
            "Anime Series" to "anime-series",
            "Anime Movies" to "anime-movies",
            "Movies" to "movies",
            "Cartoon" to "cartoon",
            "Hindi" to "hindi",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
            "Cartoon Network" to "cartoon-network",
            "Disney" to "disney",
            "Netflix" to "netflix",
            "Crunchyroll" to "crunchyroll",
            "Action" to "action",
            "Comedy" to "comedy",
        )
    }
}
