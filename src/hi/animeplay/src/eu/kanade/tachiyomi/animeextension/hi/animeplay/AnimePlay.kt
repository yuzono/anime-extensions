package eu.kanade.tachiyomi.animeextension.hi.animeplay

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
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
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** AnimePlay serves AnimeDekho's catalog through its own api. */
@Source
abstract class AnimePlay : AniSource() {

    override val supportsLatest = false

    // =============================== Catalog ==============================

    // The api has no paged listing, so popular shows the home page's rows
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val home = client.get("$API_URL/home").parseAs<HomeResponse>().data
        val animes = (home.topRated + home.newSeries + home.newMovies).map { it.toSAnime() }.distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = API_URL.toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addQueryParameter("q", query.trim())
            .build()
        return AnimesPage(client.get(url).parseAs<SearchResponse>().results.map { it.toSAnime() }, false)
    }

    // =============================== Details ==============================

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/anime/${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val info = client.get("$API_URL/info/${anime.url}", CacheControl.FORCE_NETWORK).parseAs<InfoDto>()
        return SAnimeUpdate(
            anime = if (fetchDetails) info.toSAnime().apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeList(anime.url, info) else episodes,
        )
    }

    // ============================== Episodes ==============================

    // The info response only lists the first season's episodes
    private suspend fun episodeList(id: String, info: InfoDto): List<SEpisode> {
        if (info.isMovie) {
            // Some movies list no episode: they play by their own id
            return info.episodesList.take(1).map { it.toSEpisode(isMovie = true) }.ifEmpty {
                listOf(
                    SEpisode.create().apply {
                        url = id
                        name = "Movie"
                        episode_number = 1F
                    },
                )
            }
        }

        val firstSeason = info.episodesList.firstOrNull()?.season?.toIntOrNull()
        val otherSeasons = info.seasonsList.filter { it != firstSeason }
        val episodes = info.episodesList + otherSeasons.parallelFlatMap { season ->
            client.get("$API_URL/episodes/$id/$season").parseAs<SeasonResponse>().episodes
        }
        return episodes.map { it.toSEpisode(isMovie = false) }
            .sortedWith(compareByDescending<SEpisode> { SEASON_REGEX.find(it.url)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }.thenByDescending { it.episode_number })
    }

    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/watch/${episode.url}"

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // Movies are embedded by their slug, which the site sometimes suffixes like an episode
        val servers = listOf(episode.url, "${episode.url}-1x1").distinct().firstNotNullOfOrNull { id ->
            runCatching { client.get("$API_URL/embed/$id", CacheControl.FORCE_NETWORK).parseAs<EmbedResponse>().servers }
                .getOrNull()?.takeIf(List<ServerDto>::isNotEmpty)
        }.orEmpty()

        return servers.mapNotNull { server ->
            val url = playableUrl(server.url) ?: return@mapNotNull null
            val name = listOfNotNull(server.name, server.quality?.takeIf(String::isNotBlank)).joinToString(" - ")
            Hoster(hosterUrl = url, hosterName = name, internalData = url)
        }.distinctBy { it.internalData }
    }

    /** The player url of a server this source can play, unwrapping the site's own player page. */
    private fun playableUrl(url: String): String? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val host = httpUrl.host
        return when {
            httpUrl.encodedPath.endsWith("/play2.php") -> httpUrl.queryParameter("id")
                ?.let { runCatching { String(Base64.decode(it, Base64.DEFAULT)) }.getOrNull() }
                ?.takeIf { it.toHttpUrlOrNull()?.host?.let(AbyssExtractor::isAbyssHost) == true }
            FireplayerExtractor.isFireplayerUrl(url) -> url
            AbyssExtractor.isAbyssHost(host) -> url
            "vidmoly" in host -> url
            else -> null
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val prefix = "${hoster.hosterName} - "
        return when {
            FireplayerExtractor.isFireplayerUrl(url) -> fireplayerExtractor.videosFromUrl(url, SITE_URL, prefix)
            AbyssExtractor.isAbyssHost(url.toHttpUrl().host) -> abyssExtractor.videosFromUrl(url, prefix)
            else -> vidMolyExtractor.videosFromUrl(url, prefix)
        }
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }

    companion object {
        private const val API_URL = "https://animedekho-api-6ai.pages.dev/api"

        // The site the players are embedded on, which FirePlayer checks
        private const val SITE_URL = "https://animedekho.tv/"

        private val SEASON_REGEX = Regex("""-(\d+)x\d+$""")
    }
}
