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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchListing("movies", "", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) return searchByQuery(query)

        val library = filters.firstInstanceOrNull<Filters.LibraryFilter>()?.selected
        return fetchListing(library?.contentType ?: "movies", library?.id.orEmpty(), page)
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
        if (sanitizedQuery.isBlank()) return AnimesPage(emptyList(), false)

        val url = "$apiUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("search", sanitizedQuery)
            .build()

        // The API answers with an error object instead of a list when the search fails
        val result = client.get(url, headers, ensureSuccess = false).parseAs<JsonElement>()
        if (result is JsonObject) {
            val error = result.parseAs<FmFtpError>()
            // The query is used as a pattern, so characters such as ( or [ make the database reject it
            if (error.name == DATABASE_ERROR) return AnimesPage(emptyList(), false)
            throw IOException(error.message ?: "Search failed")
        }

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

    override fun getFilterList() = Filters.getFilterList()

    private fun watchUrl(path: String): HttpUrl = "$baseUrl$path".toHttpUrl()

    private fun HttpUrl.queryParameterOrThrow(name: String): String = queryParameter(name) ?: throw IOException("Missing '$name' in $this")

    companion object {
        private const val DATABASE_ERROR = "SequelizeDatabaseError"
    }
}
