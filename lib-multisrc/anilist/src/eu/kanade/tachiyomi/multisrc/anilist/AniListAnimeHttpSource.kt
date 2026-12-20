package eu.kanade.tachiyomi.multisrc.anilist

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

abstract class AniListAnimeHttpSource : AniSource() {
    override val supportsLatest = true
    val json by injectLazy<Json>()

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails) return SAnimeUpdate(anime, episodes)
        client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
            return SAnimeUpdate(detailsParse(response).apply { url = anime.url }, episodes)
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = throw UnsupportedOperationException()

    /* =============================== Mapping AniList <> Source =============================== */
    abstract fun mapAnimeDetailUrl(animeId: Int): String

    abstract fun mapAnimeId(animeDetailUrl: String): Int

    open fun getPreferredTitleLanguage(): TitleLanguage = TitleLanguage.ROMAJI

    /* ===================================== Popular Anime ===================================== */
    protected open fun popularRequest(page: Int): Request = buildAnimeListRequest(
        query = ANIME_LIST_QUERY,
        variables = AnimeListVariables(
            page = page,
            sort = AnimeListVariables.MediaSort.TRENDING_DESC,
        ),
    )

    protected open fun popularParse(response: Response): AnimesPage = parseAnimeListResponse(response)

    /* ===================================== Latest Anime ===================================== */
    protected open fun latestRequest(page: Int): Request = buildAnimeListRequest(
        query = LATEST_ANIME_LIST_QUERY,
        variables = AnimeListVariables(
            page = page,
            sort = AnimeListVariables.MediaSort.START_DATE_DESC,
        ),
    )

    protected open fun latestParse(response: Response): AnimesPage = parseAnimeListResponse(response)

    /* ===================================== Search Anime ===================================== */
    protected open fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = AniListFilters.getSearchParameters(filters)

        val variablesObject = buildJsonObject {
            put("page", page)
            put("perPage", 30)
            put("isAdult", false)
            put("type", "ANIME")
            put("sort", params.sort)
            if (query.isNotBlank()) put("search", query)

            if (params.genres.isNotEmpty()) {
                putJsonArray("genres") {
                    params.genres.forEach { add(it) }
                }
            }

            if (params.format.isNotEmpty()) {
                putJsonArray("format") {
                    params.format.forEach { add(it) }
                }
            }

            if (params.season.isBlank() && params.year.isNotBlank()) {
                put("year", "${params.year}%")
            }

            if (params.season.isNotBlank() && params.year.isBlank()) {
                throw Exception("Year cannot be blank if season is set")
            }

            if (params.season.isNotBlank() && params.year.isNotBlank()) {
                put("season", params.season)
                put("seasonYear", params.year)
            }

            if (params.status.isNotBlank()) {
                put("status", params.status)
            }
        }
        val variables = json.encodeToString(variablesObject)

        return buildRequest(query = SORT_QUERY, variables = variables)
    }

    protected open fun searchParse(response: Response): AnimesPage = parseAnimeListResponse(response)

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AniListFilters.FILTER_LIST

    /* ===================================== Anime Details ===================================== */
    protected open fun detailsRequest(anime: SAnime): Request = buildRequest(
        query = ANIME_DETAILS_QUERY,
        variables = json.encodeToString(AnimeDetailsVariables(mapAnimeId(anime.url))),
    )

    protected open fun detailsParse(response: Response): SAnime {
        val media = response.parseAs<AniListAnimeDetailsResponse>().data.media

        return media.toSAnime()
    }

    override fun getAnimeUrl(anime: SAnime): String = anime.url

    /* ==================================== AniList Utility ==================================== */
    private fun buildAnimeListRequest(
        query: String,
        variables: AnimeListVariables,
    ): Request = buildRequest(query, json.encodeToString(variables))

    private fun buildRequest(query: String, variables: String): Request {
        val requestBody = FormBody.Builder()
            .add("query", query)
            .add("variables", variables)
            .build()

        return POST(url = "https://graphql.anilist.co", body = requestBody)
    }

    private fun parseAnimeListResponse(response: Response): AnimesPage {
        val page = response.parseAs<AniListAnimeListResponse>().data.page

        return AnimesPage(
            animes = page.media.map { it.toSAnime() },
            hasNextPage = page.pageInfo.hasNextPage,
        )
    }

    private fun AniListMedia.toSAnime(): SAnime {
        val otherNames = when (getPreferredTitleLanguage()) {
            TitleLanguage.ROMAJI -> listOfNotNull(title.english, title.native)
            TitleLanguage.ENGLISH -> listOfNotNull(title.romaji, title.native)
            TitleLanguage.NATIVE -> listOfNotNull(title.romaji, title.english)
        }
        val newDescription = buildString {
            append(
                description
                    ?.replace("<br>\n<br>", "\n")
                    ?.replace("<.*?>".toRegex(), ""),
            )
            if (otherNames.isNotEmpty()) {
                appendLine()
                appendLine()
                append("Other name(s): ${otherNames.joinToString(", ")}")
            }
        }
        val media = this

        return SAnime.create().apply {
            url = mapAnimeDetailUrl(media.id)
            title = parseTitle(media.title)
            author = media.studios.nodes.joinToString(", ") { it.name }
            description = newDescription
            genre = media.genres.joinToString(", ")
            status = when (media.status) {
                AniListMedia.Status.RELEASING -> SAnime.ONGOING
                AniListMedia.Status.FINISHED -> SAnime.COMPLETED
                AniListMedia.Status.NOT_YET_RELEASED -> SAnime.LICENSED
                AniListMedia.Status.CANCELLED -> SAnime.CANCELLED
                AniListMedia.Status.HIATUS -> SAnime.ON_HIATUS
            }
            thumbnail_url = media.coverImage.large
        }
    }

    private fun parseTitle(title: AniListMedia.Title): String = when (getPreferredTitleLanguage()) {
        TitleLanguage.ROMAJI -> title.romaji
        TitleLanguage.ENGLISH -> title.english ?: title.romaji
        TitleLanguage.NATIVE -> title.native ?: title.romaji
    }

    enum class TitleLanguage {
        ROMAJI,
        ENGLISH,
        NATIVE,
    }
}
