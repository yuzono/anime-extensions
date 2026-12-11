package eu.kanade.tachiyomi.animeextension.en.flixhub

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response

@Source
abstract class FlixHub : AniSource() {

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    private val ajaxHeaders by lazy {
        headers.newBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "application/json")
            .build()
    }

    // All Movies is the popular list
    override suspend fun getPopularAnime(page: Int): AnimesPage = parseListPage(client.get("$baseUrl/movies?page=$page", headers))

    // Latest Series is the latest updates
    override suspend fun getLatestUpdates(page: Int): AnimesPage = parseListPage(client.get("$baseUrl/tv-series?sort=latest&page=$page", headers))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = "$baseUrl/search/suggestions".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .build()
            val animes = client.get(url, ajaxHeaders).parseAs<SearchResponse>().results.orEmpty()
                .filter { it.isAvailable == true }
                .mapNotNull { result ->
                    val title = result.title?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val watchUrl = result.watchUrl?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    SAnime.create().apply {
                        this.title = title
                        setUrlWithoutDomain(watchUrl)
                        thumbnail_url = result.poster?.takeIf { it.isNotEmpty() }
                            ?.let { baseUrl.toHttpUrl().resolve(it)?.toString() }
                    }
                }
            return AnimesPage(animes, false)
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected ?: "movies"
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.selected ?: "all"
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: "latest"

        return parseListPage(client.get(browseUrl(type, category, sort, page), headers))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        CategoryFilter(),
        SortFilter(),
    )

    private fun browseUrl(type: String, category: String, sort: String, page: Int): HttpUrl {
        val section = when {
            category == "kidztime" -> "kidztime"
            type == "movies" -> "movies"
            else -> "tv-series"
        }
        return "$baseUrl/$section".toHttpUrl().newBuilder().apply {
            if (section != "kidztime" && category != "all") addQueryParameter("category", category)
            if (section == "tv-series") addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
        }.build()
    }

    private fun parseListPage(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select("article.flixhub-content-card, article.movie-card-final").mapNotNull { element ->
            val href = element.selectFirst("a.movie-card-poster-link")?.absUrl("href")?.takeIf { it.isNotEmpty() }
                ?: element.absUrl("data-watch-url").takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val title = element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotEmpty() }
                ?: element.selectFirst("a")?.attr("aria-label")?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = element.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotEmpty() }
            }
        }
        val hasNextPage = document.selectFirst("#listingLoadMoreBtn") != null
        return AnimesPage(animes, hasNextPage)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val document = client.get(baseUrl + anime.url, headers).asJsoup()

        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst("h1.movie-title, h1.player-movie-details-title")?.text()?.takeIf { it.isNotEmpty() } ?: anime.title
            thumbnail_url = document.selectFirst("div.player-movie-details-poster img")?.absUrl("src")?.takeIf { it.isNotEmpty() }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
                ?: anime.thumbnail_url
            description = document.selectFirst("#playerMovieDescText")?.text()
                ?: document.selectFirst(".player-movie-description")?.text()
            genre = document.select("a.player-movie-badge--link").joinToString { it.text() }.takeIf { it.isNotEmpty() }
            author = document.selectFirst("span.player-movie-crew-name")?.text()
            // The page shows no release status, so only movies are known to be finished
            status = if (anime.url.contains(MOVIE_PATH)) SAnime.COMPLETED else SAnime.UNKNOWN
        }
    }

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        if (anime.url.contains(MOVIE_PATH)) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        val document = client.get(baseUrl + anime.url, headers).asJsoup()

        val entries = document.select("article.player-sidebar-card").mapNotNull { element ->
            val href = element.selectFirst("a.player-sidebar-card-link")?.absUrl("href")
                ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val seasonLabel = element.attr("data-season-number").ifBlank { "1" }
            val title = element.selectFirst(".player-sidebar-card-title")?.text()?.takeIf { it.isNotEmpty() }
            SidebarEpisode(
                url = href,
                seasonLabel = seasonLabel,
                season = seasonLabel.toIntOrNull() ?: 1,
                title = title,
                number = title?.let { EPISODE_NUMBER_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() },
            )
        }
        if (entries.isEmpty()) {
            // Fallback to single episode if no episodes found in sidebar
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Episode 1"
                    episode_number = 1F
                },
            )
        }

        // The sidebar is taken to list the oldest episode first, unless its own episode numbers say otherwise
        val firstKey = entries.first().sortKey
        val lastKey = entries.last().sortKey
        val oldestFirst = if (firstKey != null && lastKey != null && firstKey > lastKey) entries.reversed() else entries
        val multipleSeasons = entries.distinctBy { it.season }.size > 1

        return oldestFirst.mapIndexed { index, entry ->
            val number = entry.number ?: (index + 1)
            SEpisode.create().apply {
                setUrlWithoutDomain(entry.url)
                name = "S${entry.seasonLabel} ${entry.title ?: "Episode ${index + 1}"}"
                // Season and episode share one number, so S1E1 and S2E1 stay distinct and sorted
                episode_number = if (multipleSeasons) {
                    "${entry.season}.${number.toString().padStart(3, '0')}".toFloat()
                } else {
                    number.toFloat()
                }
            }
        }.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Direct Stream", hosterUrl = baseUrl + episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val document = client.get(hoster.hosterUrl, headers).asJsoup()
        val videoUrl = (document.selectFirst("video source[src]") ?: document.selectFirst("source[src]"))
            ?.absUrl("src")?.takeIf { it.isNotEmpty() }
            ?: return emptyList()

        val extension = if (videoUrl.contains(".mkv")) "MKV" else "MP4"
        return listOf(
            Video(
                videoUrl = videoUrl,
                videoTitle = "Direct ($extension)",
                headers = headers,
            ),
        )
    }

    private class SidebarEpisode(
        val url: String,
        val seasonLabel: String,
        val season: Int,
        val title: String?,
        val number: Int?,
    ) {
        val sortKey: Int? get() = number?.let { season * 100_000 + it }
    }

    companion object {
        private const val MOVIE_PATH = "/watch/movie/"
        private val EPISODE_NUMBER_REGEX = Regex("""E(\d+)""")
    }
}
