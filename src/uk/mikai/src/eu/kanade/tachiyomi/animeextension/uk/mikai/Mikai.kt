package eu.kanade.tachiyomi.animeextension.uk.mikai

import aniyomi.lib.universalextractor.UniversalExtractor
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
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class Mikai : AniSource() {

    override val supportsLatest = false

    private val apiUrl = "https://api.mikai.me/public/v1"

    private val universalExtractor by lazy { UniversalExtractor(client) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    // ============================== Popular ===============================
    // The site has a single feed, so it doubles as popular and there is no latest listing.

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchList(page, null, AnimeFilterList())

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = fetchList(page, query.trim().takeIf { it.isNotEmpty() }, filters)

    private suspend fun fetchList(page: Int, query: String?, filters: AnimeFilterList): AnimesPage {
        val url = "$apiUrl/anime".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_SIZE.toString())
            if (query != null) {
                addQueryParameter("search", query)
            } else {
                val (sort, order) = filters.firstInstanceOrNull<SortFilter>()?.toQuery() ?: ("updated" to "desc")
                addQueryParameter("sort", sort)
                addQueryParameter("order", order)
                filters.firstInstanceOrNull<FormatFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() }
                    ?.let { addQueryParameter("formats", it.joinToString(",")) }
                filters.firstInstanceOrNull<GenreFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() }
                    ?.let { addQueryParameter("genres", it.joinToString(",")) }
                filters.firstInstanceOrNull<YearFromFilter>()?.state?.toIntOrNull()
                    ?.let { addQueryParameter("yearFrom", it.toString()) }
                filters.firstInstanceOrNull<YearToFilter>()?.state?.toIntOrNull()
                    ?.let { addQueryParameter("yearTo", it.toString()) }
            }
        }.build()
        val items = client.get(url).parseAs<AnimeListResponse>().result
        return AnimesPage(items.mapNotNull { it.toSAnimeOrNull() }, items.size >= PAGE_SIZE)
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Фільтри не працюють при текстовому пошуку"),
        FormatFilter(),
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
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime = client.get("$apiUrl/anime/${anime.titleId()}").parseAs<AnimeResponse>().result?.toSAnime()
        ?: throw Exception("Mikai title ${anime.url} was not found")

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val numbers = player(anime.titleId()).releases.flatMap { it.episodes }
            .mapNotNull { it.number }
            .distinct()
            .sortedDescending()
        return numbers.map { number ->
            SEpisode.create().apply {
                url = "${anime.url}|${number.formatNumber()}"
                name = "Серія ${number.formatNumber()}"
                episode_number = number
            }
        }
    }

    private suspend fun player(titleId: String): Player = client.get("$apiUrl/anime/$titleId/player").parseAs<PlayerResponse>().result
        ?: throw Exception("Mikai player is unavailable for $titleId")

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val similar = runCatching {
            client.get("$apiUrl/anime/${anime.titleId()}").parseAs<AnimeResponse>().result?.similar
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        }.orEmpty()
        return listOf(Related("Схожі", similar.mapNotNull { it.toSAnimeOrNull() }))
            .filter { it.animes.isNotEmpty() }
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val number = episode.number()
        return player(episode.titleId()).releases
            .filter { release -> release.episodes.any { it.number?.formatNumber() == number } }
            .map { release ->
                Hoster(
                    hosterName = release.groupTitle(),
                    internalData = "${episode.url.substringBefore('|')}|${release.id}|$number",
                )
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split('|')
        if (parts.size != 3) return emptyList()
        val release = player(parts[0].titleIdFromUrl()).releases.firstOrNull { it.id == parts[1] } ?: return emptyList()
        val episode = release.episodes.firstOrNull { it.number?.formatNumber() == parts[2] } ?: return emptyList()
        return episode.sources.flatMap { source ->
            val url = source.embedUrl?.takeIf { it.isNotBlank() } ?: return@flatMap emptyList()
            try {
                universalExtractor.videosFromUrl(url, embedHeaders(source.provider), prefix = source.provider ?: "Mikai")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
        }.distinctBy { it.videoUrl }
    }

    // Moon only serves its player when the request carries no referrer.
    private fun embedHeaders(provider: String?): Headers = if (provider.equals("moon", ignoreCase = true)) headers.newBuilder().removeAll("Referer").build() else headers

    // ============================= Utilities ==============================

    override fun getEpisodeUrl(episode: SEpisode): String = baseUrl + episode.url.substringBefore('|')

    private fun SAnime.titleId(): String = url.titleIdFromUrl()

    private fun SEpisode.titleId(): String = url.substringBefore('|').titleIdFromUrl()

    private fun SEpisode.number(): String = url.substringAfter('|')

    companion object {
        private const val PAGE_SIZE = 30
    }
}
