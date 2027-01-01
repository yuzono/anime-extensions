package eu.kanade.tachiyomi.animeextension.hi.dorabash

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/**
 * A Doraemon site behind Cloudflare, which the app clears in its WebView. Each listing fits on one
 * page and the site's search lists nothing, so the catalog is filtered locally.
 */
@Source
abstract class DoraBash : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = AnimesPage(listing(TYPES[1].second), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.size < 2) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${url.pathSegments[0]}/${url.pathSegments[1]}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        val type = TYPES[filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0].second
        val types = if (type.isEmpty()) TYPES.map { it.second }.filter(String::isNotEmpty) else listOf(type)
        val animes = types.parallelFlatMap { listing(it) }.distinctBy { it.url }
        val words = query.trim().lowercase()
        return AnimesPage(if (words.isEmpty()) animes else animes.filter { words in it.title.lowercase() }, false)
    }

    // Cards link to the newest episode; the details resolve it to its series
    private suspend fun listing(type: String): List<SAnime> = client.get("$baseUrl/anime-type/$type/").useAsJsoup()
        .select("article.anime-card").mapNotNull { card ->
            // Prefer the series link, which stays the same as new episodes come out
            val link = card.selectFirst("a[href*=/series/]") ?: card.selectFirst("a[href*=/watch/]") ?: return@mapNotNull null
            val image = card.selectFirst("img")
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.attr("title").ifEmpty { image?.attr("alt")?.removeSuffix(" poster").orEmpty() }
                    .ifEmpty { return@mapNotNull null }
                thumbnail_url = image?.absUrl("src")
            }
        }

    override fun getFilterList() = AnimeFilterList(TypeFilter())

    private class TypeFilter : AnimeFilter.Select<String>("Type", TYPES.map { it.first }.toTypedArray())

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val (seriesUrl, document) = seriesPage(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, seriesUrl ?: anime.url) else episodes,
        )
    }

    /** The series page of an entry, or the watch page itself for a movie without one. */
    private suspend fun seriesPage(anime: SAnime): Pair<String?, Document> {
        val page = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        if (!anime.url.startsWith("/watch/")) return anime.url to page
        val seriesUrl = page.selectFirst("div.anime-data h4 a[href]")?.absUrl("href")?.ifEmpty { null }
            ?: return null to page
        return seriesUrl to client.get(seriesUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("meta[property=og:title]")?.attr("content")?.substringBeforeLast(" - ")?.trim()
            ?: document.selectFirst("div.anime-data h4")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("div.relative img")?.absUrl("src")
        description = (document.selectFirst("section[aria-label=Anime Overview]") ?: document.selectFirst("div.anime-synopsis"))
            ?.select("p")?.joinToString("\n\n") { it.text() }?.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(document: Document, pageUrl: String): List<SEpisode> {
        // Season ids with their labels, oldest first
        val seasons = document.select("button[data-season]").map { it.attr("data-season") to it.text() }
            .ifEmpty { listOfNotNull(document.selectFirst("#seasonContent")?.attr("data-season")?.let { it to "" }) }
            .filter { it.first.isNotEmpty() }
            .distinctBy { it.first }
        if (seasons.isEmpty()) {
            // A movie plays on its own watch page
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(baseUrl.toHttpUrl().resolve(pageUrl)!!.toString())
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        // Each season numbers its episodes from 1, so they are only sorted within their season
        return seasons.reversed().parallelFlatMap { (season, label) ->
            val url = "$baseUrl/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
                .addQueryParameter("action", "get_episodes")
                .addQueryParameter("anime_id", season)
                .addQueryParameter("page", "1")
                .addQueryParameter("order", "desc")
                .build()
            client.get(url).parseAs<EpisodesResponse>().data.episodes
                .map { it.toSEpisode(label.takeIf { seasons.size > 1 }) }
                .sortedByDescending { it.episode_number }
        }.distinctBy { it.url }
    }

    private fun EpisodeDto.toSEpisode(season: String?) = SEpisode.create().apply {
        setUrlWithoutDomain(this@toSEpisode.url)
        val number = metaNumber?.toFloatOrNull() ?: NUMBER_REGEX.find(this@toSEpisode.number.orEmpty())?.value?.toFloatOrNull()
        episode_number = number ?: 0F
        name = listOfNotNull(season?.ifEmpty { null }, this@toSEpisode.number, title?.ifEmpty { null }).joinToString(" - ").ifEmpty { "Episode" }
    }

    // ============================ Video Links =============================

    // Servers carry their name and player url, each base64-encoded, as "name:url"
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK)
        .useAsJsoup()
        .select("div.player-selection span[data-embed-id]")
        .mapNotNull { span ->
            val (name, url) = span.attr("data-embed-id").split(':', limit = 2)
                .takeIf { it.size == 2 }
                ?.map { String(Base64.decode(it, Base64.DEFAULT)) }
                ?: return@mapNotNull null
            if (!isSupported(url)) return@mapNotNull null
            val audio = if (span.closest(".player-dub") != null) "Dub" else "Sub"
            Hoster(hosterUrl = url, hosterName = "${span.text().ifEmpty { name }} ($audio)", internalData = url)
        }

    private fun isSupported(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return AbyssExtractor.isAbyssHost(host) || FILEMOON_HOSTS.any { it in host }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val prefix = "${hoster.hosterName} - "
        return if (AbyssExtractor.isAbyssHost(url.toHttpUrl().host)) {
            abyssExtractor.videosFromUrl(url, prefix)
        } else {
            filemoonExtractor.videosFromUrl(url, prefix, headers, "$baseUrl/")
        }
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }

    companion object {
        private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val FILEMOON_HOSTS = listOf("filemoon", "byse", "bysevepoin", "bysekoze")
        private val TYPES = listOf(
            "All" to "",
            "Series" to "tv",
            "Movies" to "movie",
            "Short Movies" to "short-movie",
            "Specials" to "specials",
        )
    }
}
