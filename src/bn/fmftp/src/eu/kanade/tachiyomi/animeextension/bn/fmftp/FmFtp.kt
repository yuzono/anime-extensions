package eu.kanade.tachiyomi.animeextension.bn.fmftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

@Source
abstract class FmFtp : AniSource() {

    override val supportsLatest = false

    private val apiUrl: String
        get() = "$baseUrl/api"

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchListing("movies", "", page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) return searchByQuery(query)

        val movieLibrary = filters.firstInstanceOrNull<Filters.MovieLibraryFilter>()?.selected.orEmpty()
        val tvLibrary = filters.firstInstanceOrNull<Filters.TvLibraryFilter>()?.selected.orEmpty()
        return when {
            tvLibrary.isNotEmpty() -> fetchListing("tv-shows", tvLibrary, page)
            else -> fetchListing("movies", movieLibrary, page)
        }
    }

    private suspend fun fetchListing(contentType: String, libraryId: String, page: Int): AnimesPage {
        val url = "$apiUrl/$contentType".toHttpUrl().newBuilder().apply {
            if (libraryId.isNotEmpty()) addQueryParameter("library", libraryId)
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "20")
        }.build()

        val result = client.get(url, headers).parseAs<FmFtpResponse>()
        return AnimesPage(result.data.map { it.toSAnime() }, result.hasNextPage)
    }

    private suspend fun searchByQuery(query: String): AnimesPage {
        // Apostrophes and quotes break the site's search API server side
        val sanitizedQuery = query.replace("'", "").replace("\"", "")
        val url = "$apiUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("search", sanitizedQuery)
            .build()

        // The API answers {"success":false} instead of a list when the search fails
        val result = client.get(url, headers, ensureSuccess = false).parseAs<JsonElement>()
        if (result !is JsonArray) return AnimesPage(emptyList(), false)

        val lowerQuery = sanitizedQuery.lowercase()
        val animes = result.parseAs<List<FmFtpContent>>()
            .sortedByDescending { diceCoefficient(it.title.lowercase(), lowerQuery) }
            .map { it.toSAnime() }
        return AnimesPage(animes, false)
    }

    private fun diceCoefficient(s1: String, s2: String): Double {
        val bigrams1 = s1.windowed(2).toSet()
        val bigrams2 = s2.windowed(2).toSet()
        if (bigrams1.isEmpty() || bigrams2.isEmpty()) return 0.0
        return 2.0 * bigrams1.intersect(bigrams2).size / (bigrams1.size + bigrams2.size)
    }

    // =========================== Anime Details ============================

    // Everything but the episodes comes with the listing
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val animeUrl = watchUrl(anime.url)
        val id = animeUrl.queryParameterOrThrow("id")

        if (animeUrl.queryParameterOrThrow("type") == FmFtpContent.TYPE_MOVIE) {
            return listOf(
                SEpisode.create().apply {
                    name = "Play Movie"
                    url = "/watch?type=movies&id=$id"
                    episode_number = 1F
                },
            )
        }

        return client.get("$apiUrl/tv-shows/$id?fields=episodes", headers)
            .parseAs<FmFtpContent>()
            .episodes.orEmpty()
            .map { it.toSEpisode(id) }
            .sortedByDescending { it.episode_number }
    }

    // The episode url holds stream parameters, the site's own page is /watch?type=TV_SHOW&id=<show>&episode=<episode>
    override fun getEpisodeUrl(episode: SEpisode): String {
        val url = "$baseUrl${episode.url}".toHttpUrlOrNull() ?: return super.getEpisodeUrl(episode)
        val id = url.queryParameter("id") ?: return super.getEpisodeUrl(episode)
        val showId = url.queryParameter("show")

        return "$baseUrl/watch".toHttpUrl().newBuilder()
            .addQueryParameter("type", if (showId == null) FmFtpContent.TYPE_MOVIE else FmFtpContent.TYPE_TV_SHOW)
            .addQueryParameter("id", showId ?: id)
            .apply { if (showId != null) addQueryParameter("episode", id) }
            .build()
            .toString()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = watchUrl(episode.url)
        val streamUrl = "$apiUrl/stream/video/stream".toHttpUrl().newBuilder()
            .addQueryParameter("type", episodeUrl.queryParameterOrThrow("type"))
            .addQueryParameter("id", episodeUrl.queryParameterOrThrow("id"))
            .build()

        return listOf(
            Video(
                videoUrl = streamUrl.toString(),
                videoTitle = "Direct",
                headers = headers,
            ),
        ).toHosterList()
    }

    // ============================== Filters ===============================

    override fun getFilterList() = Filters.getFilterList()

    // ============================== Utilities =============================

    private fun watchUrl(path: String): HttpUrl = "$baseUrl$path".toHttpUrl()

    private fun HttpUrl.queryParameterOrThrow(name: String): String = queryParameter(name) ?: throw IOException("Missing '$name' in $this")
}
