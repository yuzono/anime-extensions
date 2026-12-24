package eu.kanade.tachiyomi.animeextension.ru.aniliberty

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
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import java.io.IOException

@Source
abstract class AniLiberty : AniSource() {

    override val supportsLatest = true

    private val apiRoot get() = "$baseUrl/api/v1"

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalog(page, SORT_RATING, AnimeFilterList())

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = catalog(page, SORT_LATEST, AnimeFilterList())

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            if (page > 1) return AnimesPage(emptyList(), false)
            val url = apiUrl("/app/search/releases").newBuilder()
                .addQueryParameter("query", query.trim())
                .build()
            return AnimesPage(apiGet(url, allowMirror = false).parseAs<List<Release>>().mapNotNull { it.toSAnimeOrNull(baseUrl) }, false)
        }
        val sorting = filters.firstInstanceOrNull<SortFilter>()?.toApiValue() ?: SORT_LATEST
        return catalog(page, sorting, filters)
    }

    private suspend fun catalog(page: Int, sorting: String, filters: AnimeFilterList): AnimesPage {
        val url = apiUrl("/anime/catalog/releases").newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_LIMIT.toString())
            addQueryParameter("f[sorting]", sorting)
            filters.applyCatalogParams(this)
        }.build()
        val response = apiGet(url).parseAs<CatalogResponse>()
        val pagination = response.meta?.pagination
        return AnimesPage(
            animes = response.data.mapNotNull { it.toSAnimeOrNull(baseUrl) },
            hasNextPage = pagination != null && pagination.currentPage < pagination.totalPages,
        )
    }

    private fun AnimeFilterList.applyCatalogParams(builder: HttpUrl.Builder) {
        firstInstanceOrNull<TypeFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter("f[types]", it.joinToString(",")) }
        firstInstanceOrNull<StatusFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter("f[publish_statuses]", it.joinToString(",")) }
        firstInstanceOrNull<GenreFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter("f[genres]", it.joinToString(",")) }
        firstInstanceOrNull<YearFromFilter>()?.state?.toIntOrNull()?.takeIf { it >= 1900 }
            ?.let { builder.addQueryParameter("f[years][from_year]", it.toString()) }
        firstInstanceOrNull<YearToFilter>()?.state?.toIntOrNull()?.takeIf { it >= 1900 }
            ?.let { builder.addQueryParameter("f[years][to_year]", it.toString()) }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Фильтры не работают при текстовом поиске"),
        TypeFilter(),
        StatusFilter(),
        GenreFilter(),
        YearFromFilter(),
        YearToFilter(),
        SortFilter(),
    )

    // ========================= Details & Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val release = if (fetchDetails || fetchEpisodes) {
            apiGet(apiUrl("/anime/releases/${anime.url}")).parseAs<Release>()
                .takeIf { it.id.toString() == anime.url }
        } else {
            null
        }
        return SAnimeUpdate(
            anime = if (fetchDetails) release?.toSAnimeOrNull(baseUrl) ?: anime else anime,
            episodes = if (fetchEpisodes) release?.toEpisodes() ?: episodes else episodes,
        )
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/releases/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String = "$baseUrl/anime/releases/${episode.url.substringBefore('|')}"

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val franchises = runCatching {
            apiGet(apiUrl("/anime/franchises/release/${anime.url}")).parseAs<List<Franchise>>()
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }
        val releases = franchises.flatMap { franchise ->
            franchise.franchiseReleases
                .sortedBy { it.sortOrder ?: 0 }
                .mapNotNull { it.release?.toSAnimeOrNull(baseUrl) }
        }.distinctBy { it.url }
            .filter { it.url != anime.url }
        return listOf(Related("Франшиза", releases)).filter { it.animes.isNotEmpty() }
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "AniLiberty", internalData = episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split('|')
        if (parts.size != 2) return emptyList()
        val release = apiGet(apiUrl("/anime/releases/${parts[0]}")).parseAs<Release>()
            .takeIf { it.id.toString() == parts[0] } ?: return emptyList()
        val episode = release.episodes.firstOrNull { it.id == parts[1] } ?: return emptyList()
        return episode.toVideos(headers)
    }

    // ============================= Utilities ==============================

    private fun apiUrl(path: String): HttpUrl = "$apiRoot$path".toHttpUrl()

    private suspend fun apiGet(url: HttpUrl, allowMirror: Boolean = true): Response = try {
        client.get(url, ensureSuccess = false).let { response ->
            if (response.isSuccessful) {
                response
            } else {
                response.close()
                throw Exception("AniLiberty API returned ${response.code} for ${url.encodedPath}")
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        // A transport failure does not prove the primary never received the request,
        // so text search stays with the primary instead of replaying the query.
        if (!allowMirror) throw e
        client.get(url.newBuilder().host(API_MIRROR_HOST).build())
    }

    companion object {
        private const val PAGE_LIMIT = 30
        private const val SORT_LATEST = "FRESH_AT_DESC"
        private const val SORT_RATING = "RATING_DESC"

        // The API is also served from the old domain when the main one is unavailable.
        private const val API_MIRROR_HOST = "api.anilibria.app"
    }
}
