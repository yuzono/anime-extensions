package eu.kanade.tachiyomi.animeextension.hi.tooniboy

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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/** The streaming site of ToonHub4u, on the same platform as ToonStream. */
@Source
abstract class Tooniboy : ToroFilm() {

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

    // ============================ Video Links =============================

    override fun isSupportedEmbed(url: String): Boolean = super.isSupportedEmbed(url) || url.toHttpUrlOrNull()?.host?.let { "voe" in it } == true

    override suspend fun extraVideosFromUrl(url: String, prefix: String): List<Video> = when {
        "voe" in url.toHttpUrl().host -> voeExtractor.videosFromUrl(url, prefix)
        else -> emptyList()
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    companion object {

        private val CATEGORIES = listOf(
            "<Select>" to "",
            "Anime" to "anime",
            "Cartoon" to "cartoon",
            "Hindi" to "hindi",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
        )
    }
}
