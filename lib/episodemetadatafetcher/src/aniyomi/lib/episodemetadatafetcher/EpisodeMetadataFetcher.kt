package aniyomi.lib.episodemetadatafetcher

import eu.kanade.tachiyomi.network.await
import keiyoushi.network.get
import keiyoushi.utils.graphQLPost
import keiyoushi.utils.parseAs
import keiyoushi.utils.parseGraphQLAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Looks up anime, show and movie metadata on public databases, for sources whose own pages
 * lack episode titles, summaries, thumbnails or synopses.
 *
 * Anime: AniList, Kitsu, Jikan (MyAnimeList) and Ani.zip. TV shows and movies: Cinemeta
 * (Stremio's IMDb catalog), TVMaze and, when [tmdbApiKey] is given, TMDB.
 *
 * Every lookup is best effort: a provider that fails or times out is skipped, and a lookup that
 * finds nothing returns an empty result instead of throwing. Results are kept in memory for the
 * fetcher's lifetime, so keep one instance per source.
 *
 * @param client the source's client. Each request is limited to [REQUEST_TIMEOUT].
 * @param tmdbApiKey a TMDB API (v3) key. TMDB is skipped without one.
 */
class EpisodeMetadataFetcher(
    client: OkHttpClient,
    private val tmdbApiKey: String? = null,
) {
    private val client = client.newBuilder()
        .callTimeout(REQUEST_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .build()

    private val apiHeaders = headersOf("Accept", "application/json")

    // Kitsu's JSON:API answers 406 unless its own media type is accepted
    private val kitsuHeaders = headersOf("Accept", "application/vnd.api+json")

    private val episodeCache = ConcurrentHashMap<String, Map<Int, EpisodeMetadata>>()
    private val animeCache = ConcurrentHashMap<String, AnimeMetadata>()

    /**
     * Metadata of one episode. Any field the providers don't have is null.
     *
     * @property airdate the air date as the provider gives it, usually `yyyy-MM-dd`, sometimes
     *   with a time (`yyyy-MM-ddTHH:mm:ss.SSSZ`).
     */
    class EpisodeMetadata(
        val title: String?,
        val description: String?,
        val thumbnailUrl: String?,
        val airdate: String?,
    )

    /**
     * Metadata of an anime, with its ids on other databases for [formatDatabaseLinks].
     */
    data class AnimeMetadata(
        val synopsis: String? = null,
        val bannerUrl: String? = null,
        val altTitles: List<String> = emptyList(),
        val malId: String? = null,
        val anilistId: String? = null,
        val imdbId: String? = null,
        val tmdbId: String? = null,
        val tvdbId: String? = null,
        val anidbId: String? = null,
    )

    // ============================== Anime ===============================

    /**
     * Finds the anime called [title] (AniList, then Kitsu, then Jikan) and adds its ids on other
     * databases and its banner from Ani.zip. Returns null if no provider knows it.
     */
    suspend fun fetchAnimeMetadata(title: String): AnimeMetadata? {
        val cleanTitle = sanitizeTitle(title)
        if (cleanTitle.isBlank()) return null
        animeCache[cleanTitle]?.let { return it }

        val found = aniListMetadata(cleanTitle)
            .let { if (it?.synopsis.isNullOrBlank()) it merge kitsuMetadata(cleanTitle) else it }
            .let { if (it?.synopsis.isNullOrBlank()) it merge jikanMetadata(cleanTitle) else it }
            ?: return null

        val aniZip = if (found.malId != null || found.anilistId != null) aniZip(found.malId, found.anilistId) else null
        val ids = aniZip?.mappings
        val meta = found.copy(
            bannerUrl = found.bannerUrl ?: aniZip?.bannerUrl(),
            altTitles = (found.altTitles + aniZip?.titles.orEmpty().values.filterNotBlank()).distinct(),
            malId = found.malId ?: ids?.malId.toId(),
            anilistId = found.anilistId ?: ids?.anilistId.toId(),
            anidbId = ids?.anidbId.toId(),
            imdbId = ids?.imdbId.toId(),
            tmdbId = ids?.tmdbId.toId(),
            tvdbId = ids?.tvdbId.toId(),
        )
        animeCache[cleanTitle] = meta
        return meta
    }

    /**
     * Returns the metadata of an anime's episodes, keyed by episode number.
     *
     * Ani.zip is asked first. If it lacks a title, summary or thumbnail for some episodes, Cinemeta,
     * Kitsu and TMDB fill the gaps. Without [malId], the anime is looked up by [animeTitle].
     *
     * @param malId the anime's MyAnimeList id, or null or blank if unknown.
     * @param animeTitle the anime's title, needed when [malId] is unknown and for Cinemeta and TMDB.
     */
    suspend fun fetch(malId: String?, animeTitle: String?): Map<Int, EpisodeMetadata> {
        val title = animeTitle?.let(::sanitizeTitle)?.takeIf(String::isNotBlank)
        var resolvedMalId = malId?.takeIf(String::isNotBlank)
        if (resolvedMalId == null && title == null) return emptyMap()

        val cacheKey = "anime|${resolvedMalId.orEmpty()}|${title.orEmpty()}"
        episodeCache[cacheKey]?.let { return it }

        var anilistId: String? = null
        if (resolvedMalId == null && title != null) {
            val aniList = aniListMetadata(title)
            anilistId = aniList?.anilistId
            resolvedMalId = aniList?.malId
            // Kitsu or Jikan could find another anime than AniList did, so they are only asked
            // when AniList knows none
            if (aniList == null) {
                resolvedMalId = kitsuSearch(title)?.id?.let { kitsuMalId(it) }
                    ?: jikanSearch(title)?.malId?.takeIf { it > 0 }?.toString()
            }
        }

        var episodes = aniZip(resolvedMalId, anilistId)?.episodeMap().orEmpty()

        if (episodes.isIncomplete()) {
            coroutineScope {
                val cinemeta = async { title?.let { cinemetaEpisodes(it, season = 1, isTv = true, year = null) }.orEmpty() }
                val kitsu = async { resolvedMalId?.let { kitsuEpisodesByMalId(it) }.orEmpty() }
                val tmdb = async { title?.let { tmdbEpisodes(it, season = 1, year = null) }.orEmpty() }
                for (fallback in listOf(cinemeta, kitsu, tmdb)) {
                    if (!episodes.isIncomplete()) break
                    episodes = episodes mergeWith fallback.await()
                }
                // The lookups that are no longer needed are not awaited
                coroutineContext.cancelChildren()
            }
        }

        if (episodes.isNotEmpty()) episodeCache[cacheKey] = episodes
        return episodes
    }

    // =========================== Shows/movies ============================

    /**
     * Returns the metadata of the episodes of [season] of a show (or of a movie, as episode 1),
     * keyed by episode number. Cinemeta is asked first, then TVMaze and TMDB, then, for the first
     * season of an anime that these don't cover, Ani.zip.
     *
     * @param year the release year, to tell apart titles that share a name. Read from [title]
     *   (`Title (2019)`) when null.
     */
    suspend fun fetchMedia(
        title: String,
        season: Int = 1,
        isTv: Boolean = true,
        year: Int? = null,
    ): Map<Int, EpisodeMetadata> {
        val (cleanTitle, titleYear) = sanitizeTitleWithYear(title)
        if (cleanTitle.isBlank()) return emptyMap()
        val targetYear = year ?: titleYear
        val cacheKey = "media|$cleanTitle|$season|$isTv|$targetYear"
        episodeCache[cacheKey]?.let { return it }

        var episodes = emptyMap<Int, EpisodeMetadata>()
        coroutineScope {
            val cinemeta = async { cinemetaEpisodes(cleanTitle, season, isTv, targetYear) }
            val tvMaze = async { if (isTv) tvMazeEpisodes(cleanTitle, season, targetYear) else emptyMap() }
            val tmdb = async { tmdbEpisodes(cleanTitle, season, targetYear, isTv) }
            for (fallback in listOf(cinemeta, tvMaze, tmdb)) {
                if (!episodes.isIncomplete()) break
                episodes = episodes mergeWith fallback.await()
            }
            coroutineContext.cancelChildren()
        }

        // Ani.zip numbers an anime's episodes from 1 with no seasons, so it can only fill season 1.
        // Shows and movies reach here too, so only an anime with a close title and the same type is used
        if (episodes.isIncomplete() && season == 1) {
            val aniList = aniListMetadata(cleanTitle, strict = true)
            val malId = aniList?.malId ?: jikanSearch(cleanTitle, strict = true)?.malId?.takeIf { it > 0 }?.toString()
            aniZip(malId, aniList?.anilistId)
                ?.takeIf {
                    val type = it.mappings?.type ?: return@takeIf false
                    (type == "MOVIE") != isTv
                }
                ?.episodeMap()
                ?.let { episodes = episodes mergeWith it }
        }

        if (episodes.isNotEmpty()) episodeCache[cacheKey] = episodes
        return episodes
    }

    /**
     * Returns a movie's metadata (title, overview, backdrop and release date) from TMDB or
     * Cinemeta, or null if neither knows it.
     */
    suspend fun fetchMovieMetadata(title: String, year: Int? = null): EpisodeMetadata? {
        val (cleanTitle, titleYear) = sanitizeTitleWithYear(title)
        if (cleanTitle.isBlank()) return null
        val targetYear = year ?: titleYear

        tmdbUrl("search/movie") {
            addQueryParameter("query", cleanTitle)
            targetYear?.let { addQueryParameter("year", it.toString()) }
        }?.let { fetchJson<TmdbSearch>(it) }?.results?.firstOrNull()?.let { movie ->
            val name = movie.title ?: movie.originalTitle ?: return@let
            val releaseYear = movie.releaseDate?.take(4)?.toIntOrNull()
            if (similarityScore(cleanTitle, name, targetYear, releaseYear) >= MIN_SCORE) {
                return EpisodeMetadata(
                    title = name,
                    description = movie.overview?.ifBlank { null },
                    thumbnailUrl = tmdbImage(movie.backdropPath) ?: tmdbImage(movie.posterPath),
                    airdate = movie.releaseDate?.ifBlank { null },
                )
            }
        }

        val movie = fetchJson<CinemetaCatalog>(cinemetaSearchUrl("movie", cleanTitle))?.metas?.firstOrNull()
            ?: return null
        val name = movie.name ?: return null
        val releaseYear = movie.yearOrNull()
        if (similarityScore(cleanTitle, name, targetYear, releaseYear) < MIN_SCORE) return null
        return EpisodeMetadata(
            title = name,
            description = movie.description?.ifBlank { null },
            thumbnailUrl = movie.background?.ifBlank { null } ?: movie.poster?.ifBlank { null },
            airdate = releaseYear?.toString(),
        )
    }

    // ============================== AniList ===============================

    // Without [strict], AniList's first result is taken when no title is close: the anime paths
    // get titles from anime sites, so a short or romanized title is still the right anime
    private suspend fun aniListMetadata(title: String, strict: Boolean = false): AnimeMetadata? {
        val request = graphQLPost(
            url = ANILIST_URL,
            headers = apiHeaders,
            query = ANILIST_SEARCH_QUERY,
            variables = AniListSearchVariables(title),
        )
        val results = try {
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) return null
                response.parseGraphQLAs<AniListPageData>().page?.media.orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        // AniList ranks spin-offs and shorts above the main series at times
        val media = results.bestMatch(
            title,
            strict,
            titles = { listOf(it.title?.english, it.title?.romaji, it.title?.native) + it.synonyms.orEmpty() },
            popularity = { it.popularity ?: 0 },
        ) ?: return null

        return AnimeMetadata(
            synopsis = media.description?.stripHtml()?.ifBlank { null },
            bannerUrl = media.bannerImage?.ifBlank { null },
            altTitles = listOf(media.title?.english, media.title?.romaji, media.title?.native)
                .plus(media.synonyms.orEmpty())
                .filterNotBlank()
                .distinct(),
            malId = media.idMal?.takeIf { it > 0 }?.toString(),
            anilistId = media.id?.takeIf { it > 0 }?.toString(),
        )
    }

    // =============================== Kitsu ================================

    private suspend fun kitsuSearch(title: String): KitsuAnime? = fetchJson<KitsuAnimeList>(
        "$KITSU_URL/anime".toHttpUrl().newBuilder()
            .addQueryParameter("filter[text]", title)
            .addQueryParameter("page[limit]", SEARCH_LIMIT.toString())
            .build(),
        kitsuHeaders,
    )?.data.orEmpty().bestMatch(
        title,
        strict = false,
        titles = { anime ->
            val attributes = anime.attributes
            listOf(attributes?.canonicalTitle) + attributes?.titles.orEmpty().values + attributes?.abbreviatedTitles.orEmpty()
        },
        popularity = { -(it.attributes?.popularityRank ?: Int.MAX_VALUE) },
    )

    private suspend fun kitsuMetadata(title: String): AnimeMetadata? {
        val anime = kitsuSearch(title) ?: return null
        val attributes = anime.attributes
        return AnimeMetadata(
            synopsis = (attributes?.synopsis ?: attributes?.description)?.stripHtml()?.ifBlank { null },
            bannerUrl = attributes?.coverImage?.let { it.original ?: it.large },
            altTitles = listOf(attributes?.canonicalTitle)
                .plus(attributes?.titles.orEmpty().values)
                .plus(attributes?.abbreviatedTitles.orEmpty())
                .filterNotBlank()
                .distinct(),
            malId = kitsuMalId(anime.id),
        )
    }

    private suspend fun kitsuMalId(kitsuId: String): String? = fetchJson<KitsuMappingList>("$KITSU_URL/anime/$kitsuId/mappings".toHttpUrl(), kitsuHeaders)
        ?.data
        ?.firstOrNull { it.attributes?.externalSite == "myanimelist/anime" }
        ?.attributes
        ?.externalId

    private suspend fun kitsuEpisodesByMalId(malId: String): Map<Int, EpisodeMetadata> {
        val mappingUrl = "$KITSU_URL/mappings".toHttpUrl().newBuilder()
            .addQueryParameter("filter[externalSite]", "myanimelist/anime")
            .addQueryParameter("filter[externalId]", malId)
            .addQueryParameter("include", "item")
            .build()
        val kitsuId = fetchJson<KitsuMappingList>(mappingUrl, kitsuHeaders)?.included
            ?.firstOrNull { it.type == "anime" }
            ?.id
            ?: return emptyMap()

        val episodes = mutableMapOf<Int, EpisodeMetadata>()
        var nextUrl: HttpUrl? = "$KITSU_URL/anime/$kitsuId/episodes".toHttpUrl().newBuilder()
            .addQueryParameter("page[limit]", "20")
            .addQueryParameter("sort", "number")
            .build()
        repeat(KITSU_MAX_PAGES) {
            val page = fetchJson<KitsuEpisodeList>(nextUrl ?: return episodes, kitsuHeaders) ?: return episodes
            for (episode in page.data) {
                val attributes = episode.attributes ?: continue
                val number = attributes.number ?: continue
                episodes[number] = EpisodeMetadata(
                    title = attributes.canonicalTitle?.ifBlank { null },
                    description = (attributes.description ?: attributes.synopsis)?.stripHtml()?.ifBlank { null },
                    thumbnailUrl = attributes.thumbnail?.original?.ifBlank { null },
                    airdate = attributes.airdate?.ifBlank { null },
                )
            }
            nextUrl = page.links?.next?.toHttpUrlOrNull()
        }
        return episodes
    }

    // =============================== Jikan ================================

    private suspend fun jikanSearch(title: String, strict: Boolean = false): JikanAnime? = fetchJson<JikanAnimeList>(
        "$JIKAN_URL/anime".toHttpUrl().newBuilder()
            .addQueryParameter("q", title)
            .addQueryParameter("limit", SEARCH_LIMIT.toString())
            .build(),
    )?.data.orEmpty().bestMatch(
        title,
        strict,
        titles = { listOf(it.title, it.titleEnglish, it.titleJapanese) + it.titleSynonyms.orEmpty() },
        popularity = { it.members ?: 0 },
    )

    private suspend fun jikanMetadata(title: String): AnimeMetadata? {
        val anime = jikanSearch(title) ?: return null
        return AnimeMetadata(
            synopsis = anime.synopsis?.stripHtml()?.ifBlank { null },
            bannerUrl = anime.images?.jpg?.largeImageUrl?.ifBlank { null },
            altTitles = listOf(anime.titleEnglish, anime.titleJapanese)
                .plus(anime.titleSynonyms.orEmpty())
                .filterNotBlank()
                .distinct(),
            malId = anime.malId?.takeIf { it > 0 }?.toString(),
        )
    }

    // ============================== Ani.zip ===============================

    private suspend fun aniZip(malId: String?, anilistId: String?): AniZipResponse? {
        val url = ANIZIP_URL.toHttpUrl().newBuilder().apply {
            when {
                anilistId != null -> addQueryParameter("anilist_id", anilistId)
                malId != null -> addQueryParameter("mal_id", malId)
                else -> return null
            }
        }.build()
        return fetchJson<AniZipResponse>(url)
    }

    // Specials are keyed `S1`, `S2`…, so only the numbered keys are episodes
    private fun AniZipResponse.episodeMap(): Map<Int, EpisodeMetadata> = episodes.orEmpty().mapNotNull { (key, episode) ->
        val number = key.toIntOrNull() ?: return@mapNotNull null
        val titles = episode.title.orEmpty()
        number to EpisodeMetadata(
            title = listOf(titles["en"], titles["x-jat"], titles["ja"]).firstOrNull { !it.isNullOrBlank() },
            description = (episode.overview?.ifBlank { null } ?: episode.summary)?.stripHtml()?.ifBlank { null },
            thumbnailUrl = episode.image?.ifBlank { null },
            airdate = (episode.airDate?.ifBlank { null } ?: episode.airdate)?.ifBlank { null },
        )
    }.toMap()

    private fun AniZipResponse.bannerUrl(): String? = images?.firstOrNull { it.coverType == "Banner" && !it.url.isNullOrBlank() }?.url

    // ======================= Cinemeta (Stremio/IMDb) ======================

    private fun cinemetaSearchUrl(type: String, title: String): HttpUrl = CINEMETA_URL.toHttpUrl().newBuilder()
        .addPathSegments("catalog/$type/top")
        .addPathSegment("search=$title.json")
        .build()

    private suspend fun cinemetaEpisodes(title: String, season: Int, isTv: Boolean, year: Int?): Map<Int, EpisodeMetadata> {
        val type = if (isTv) "series" else "movie"
        val best = fetchJson<CinemetaCatalog>(cinemetaSearchUrl(type, title))?.metas.orEmpty()
            .take(MAX_CANDIDATES)
            .mapNotNull { meta ->
                val id = meta.imdbId?.ifBlank { null } ?: meta.id?.ifBlank { null } ?: return@mapNotNull null
                id to similarityScore(title, meta.name.orEmpty(), year, meta.yearOrNull())
            }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= MIN_SCORE }
            ?: return emptyMap()

        val metaUrl = CINEMETA_URL.toHttpUrl().newBuilder()
            .addPathSegments("meta/$type")
            .addPathSegment("${best.first}.json")
            .build()
        val meta = fetchJson<CinemetaMetaResponse>(metaUrl)?.meta ?: return emptyMap()
        if (!isTv) {
            return mapOf(
                1 to EpisodeMetadata(
                    title = meta.name?.trim()?.ifBlank { null },
                    description = meta.description?.stripHtml()?.ifBlank { null },
                    thumbnailUrl = meta.background?.ifBlank { null } ?: meta.poster?.ifBlank { null },
                    airdate = meta.released?.ifBlank { null } ?: meta.yearOrNull()?.toString(),
                ),
            )
        }
        return meta.videos.orEmpty()
            .filter { (it.season ?: 1) == season }
            .associate { video ->
                (video.number ?: video.episode ?: 1) to EpisodeMetadata(
                    title = video.name?.trim()?.ifBlank { null },
                    description = (video.overview?.ifBlank { null } ?: video.description)?.stripHtml()?.ifBlank { null },
                    thumbnailUrl = video.thumbnail?.trim()?.ifBlank { null },
                    airdate = video.released?.trim()?.ifBlank { null },
                )
            }
    }

    private fun CinemetaMeta.yearOrNull(): Int? = (releaseInfo ?: year)?.take(4)?.toIntOrNull()

    // =============================== TVMaze ===============================

    private suspend fun tvMazeEpisodes(title: String, season: Int, year: Int?): Map<Int, EpisodeMetadata> {
        val url = "$TVMAZE_URL/singlesearch/shows".toHttpUrl().newBuilder()
            .addQueryParameter("q", title)
            .addQueryParameter("embed", "episodes")
            .build()
        val show = fetchJson<TvMazeShow>(url) ?: return emptyMap()
        val premiered = show.premiered?.take(4)?.toIntOrNull()
        if (similarityScore(title, show.name.orEmpty(), year, premiered) < MIN_SCORE) return emptyMap()

        return show.embedded?.episodes.orEmpty()
            .filter { it.season == season && it.number != null }
            .associate { episode ->
                episode.number!! to EpisodeMetadata(
                    title = episode.name?.trim()?.ifBlank { null },
                    description = episode.summary?.stripHtml()?.ifBlank { null },
                    thumbnailUrl = episode.image?.let { it.original ?: it.medium }?.ifBlank { null },
                    airdate = episode.airdate?.trim()?.ifBlank { null },
                )
            }
    }

    // ================================ TMDB =================================

    private inline fun tmdbUrl(path: String, block: HttpUrl.Builder.() -> Unit = {}): HttpUrl? {
        val apiKey = tmdbApiKey?.ifBlank { null } ?: return null
        return TMDB_URL.toHttpUrl().newBuilder()
            .addPathSegments(path)
            .addQueryParameter("api_key", apiKey)
            .addQueryParameter("language", "en-US")
            .apply(block)
            .build()
    }

    private fun tmdbImage(path: String?): String? = path?.ifBlank { null }?.let { "$TMDB_IMAGE_URL$it" }

    // [isTv] null accepts both shows and movies
    private suspend fun tmdbEpisodes(title: String, season: Int, year: Int?, isTv: Boolean? = null): Map<Int, EpisodeMetadata> {
        val searchUrl = tmdbUrl("search/multi") {
            addQueryParameter("query", title)
            year?.let { addQueryParameter("year", it.toString()) }
        } ?: return emptyMap()
        val candidates = fetchJson<TmdbSearch>(searchUrl)?.results.orEmpty()
            .filter { if (isTv == null) it.mediaType == "movie" || it.mediaType == "tv" else it.mediaType == if (isTv) "tv" else "movie" }
            .take(MAX_CANDIDATES)

        // Animation (genre 16) wins over live action, then the better known title
        val best = candidates.mapNotNull { result ->
            val resultYear = (result.releaseDate ?: result.firstAirDate)?.take(4)?.toIntOrNull()
            var score = maxOf(
                similarityScore(title, result.name ?: result.title.orEmpty(), year, resultYear),
                similarityScore(title, result.originalName ?: result.originalTitle.orEmpty(), year, resultYear),
            )
            if (score < MIN_SCORE) {
                val alternatives = tmdbUrl("${result.mediaType}/${result.id}/alternative_titles")
                    ?.let { fetchJson<TmdbAlternativeTitles>(it) }
                score = (alternatives?.results ?: alternatives?.titles).orEmpty()
                    .maxOfOrNull { similarityScore(title, it.title.orEmpty(), year, resultYear) }
                    ?: 0
                if (score < MIN_SCORE) return@mapNotNull null
            }
            val animation = result.genreIds.orEmpty().contains(TMDB_ANIMATION_GENRE)
            Triple(result, score + if (animation) ANIMATION_BONUS else 0, animation)
        }.maxWithOrNull(
            compareBy<Triple<TmdbResult, Int, Boolean>> { it.second }
                .thenBy { it.third }
                .thenBy { it.first.voteCount ?: 0 },
        )?.first ?: return emptyMap()

        if (best.mediaType == "movie") {
            val details = tmdbUrl("movie/${best.id}")?.let { fetchJson<TmdbDetails>(it) } ?: return emptyMap()
            return mapOf(
                1 to EpisodeMetadata(
                    title = details.title ?: details.name,
                    description = details.overview?.ifBlank { null },
                    thumbnailUrl = tmdbImage(details.backdropPath) ?: tmdbImage(details.posterPath),
                    airdate = details.releaseDate?.ifBlank { null },
                ),
            )
        }

        return tmdbSeason(best.id, season)
    }

    private suspend fun tmdbSeason(id: Int, season: Int): Map<Int, EpisodeMetadata> {
        val url = tmdbUrl("tv/$id/season/$season") ?: return emptyMap()
        return fetchJson<TmdbSeason>(url)?.episodes.orEmpty().associate { episode ->
            episode.episodeNumber to EpisodeMetadata(
                title = episode.name?.trim()?.takeUnless { it.isBlank() || GENERIC_EPISODE_TITLE_REGEX.matches(it) },
                description = episode.overview?.trim()?.ifBlank { null },
                thumbnailUrl = tmdbImage(episode.stillPath),
                airdate = episode.airDate?.ifBlank { null },
            )
        }
    }

    // ============================== Utilities ==============================

    private suspend inline fun <reified T> fetchJson(url: HttpUrl, headers: Headers = apiHeaders): T? = try {
        client.get(url, headers, ensureSuccess = false).use { response ->
            if (response.isSuccessful) response.parseAs<T>() else null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun Map<Int, EpisodeMetadata>.isIncomplete(): Boolean = isEmpty() || values.any { it.title == null || it.description == null || it.thumbnailUrl == null }

    // Keeps this map's values, and fills the fields it lacks from [fallback]
    private infix fun Map<Int, EpisodeMetadata>.mergeWith(fallback: Map<Int, EpisodeMetadata>): Map<Int, EpisodeMetadata> {
        if (isEmpty()) return fallback
        if (fallback.isEmpty()) return this
        return (keys + fallback.keys).associateWith { number ->
            val primary = this[number]
            val other = fallback[number]
            EpisodeMetadata(
                title = primary?.title ?: other?.title,
                description = primary?.description ?: other?.description,
                thumbnailUrl = primary?.thumbnailUrl ?: other?.thumbnailUrl,
                airdate = primary?.airdate ?: other?.airdate,
            )
        }
    }

    private infix fun AnimeMetadata?.merge(other: AnimeMetadata?): AnimeMetadata? {
        if (this == null) return other
        if (other == null) return this
        return copy(
            synopsis = synopsis ?: other.synopsis,
            bannerUrl = bannerUrl ?: other.bannerUrl,
            altTitles = (altTitles + other.altTitles).distinct(),
            malId = malId ?: other.malId,
        )
    }

    // The closest title wins, then the most popular entry. Without [strict], the provider's first
    // result is kept when no title is close
    private fun <T> List<T>.bestMatch(
        query: String,
        strict: Boolean,
        titles: (T) -> List<String?>,
        popularity: (T) -> Int,
    ): T? {
        val best = map { item -> item to (titles(item).filterNotBlank().maxOfOrNull { similarityScore(query, it, null, null) } ?: 0) }
            .filter { it.second >= MIN_SCORE }
            .maxWithOrNull(compareBy<Pair<T, Int>> { it.second }.thenBy { popularity(it.first) })
            ?.first
        return best ?: if (strict) null else firstOrNull()
    }

    private fun Iterable<String?>.filterNotBlank(): List<String> = mapNotNull { it?.trim()?.ifBlank { null } }

    private fun String.stripHtml(): String = replace(HTML_TAG_REGEX, "").trim()

    // Strips season/episode numbers, audio, quality and release tags, and anything in brackets
    private fun sanitizeTitleWithYear(title: String): Pair<String, Int?> {
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()
        val clean = title
            .replace(SEASON_EP_REGEX, " ")
            .replace(AUDIO_DUB_REGEX, " ")
            .replace(QUALITY_CODEC_REGEX, " ")
            .replace(TAGS_REGEX, " ")
            .replace(BRACKETS_REGEX, " ")
            .replace(SEPARATORS_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return clean.ifBlank { title.trim() } to year
    }

    private fun sanitizeTitle(title: String): String = sanitizeTitleWithYear(title).first

    private fun normalize(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(COMBINING_MARK_REGEX, "")
        .replace(NON_WORD_REGEX, "")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    // 100 for the same title, 95 when only spacing differs, less the more one title adds to the
    // other, else up to 80 for the share of shared words. A matching year adds 15
    private fun similarityScore(query: String, candidate: String, queryYear: Int?, candidateYear: Int?): Int {
        val a = normalize(query)
        val b = normalize(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0
        var score = when {
            a == b -> 100
            a.replace(" ", "") == b.replace(" ", "") -> 95
            a.contains(b) || b.contains(a) -> maxOf(0, 85 - (maxOf(a.length, b.length) - minOf(a.length, b.length)) * 4)
            else -> {
                val wordsA = a.split(" ").filter { it.length >= 2 }
                val wordsB = b.split(" ").filter { it.length >= 2 }
                if (wordsA.isEmpty() || wordsB.isEmpty()) {
                    0
                } else {
                    wordsA.count { it in wordsB } * 80 / maxOf(wordsA.size, wordsB.size)
                }
            }
        }
        if (queryYear != null && queryYear == candidateYear) score += 15
        return score
    }

    companion object {
        /** The longest a single provider request may take. */
        val REQUEST_TIMEOUT = 10.seconds

        private const val ANILIST_URL = "https://graphql.anilist.co"
        private const val KITSU_URL = "https://kitsu.app/api/edge"
        private const val JIKAN_URL = "https://api.jikan.moe/v4"
        private const val ANIZIP_URL = "https://api.ani.zip/mappings"
        private const val CINEMETA_URL = "https://v3-cinemeta.strem.io"
        private const val TVMAZE_URL = "https://api.tvmaze.com"
        private const val TMDB_URL = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_URL = "https://image.tmdb.org/t/p/w500"

        private const val ANILIST_SEARCH_QUERY = $$"""
            query ($search: String) {
              Page(perPage: 10) {
                media(search: $search, type: ANIME) {
                  id
                  idMal
                  bannerImage
                  description(asHtml: false)
                  title { english romaji native }
                  synonyms
                  popularity
                }
              }
            }
        """

        private const val KITSU_MAX_PAGES = 10
        private const val SEARCH_LIMIT = 5
        private const val MAX_CANDIDATES = 10
        private const val MIN_SCORE = 50
        private const val TMDB_ANIMATION_GENRE = 16
        private const val ANIMATION_BONUS = 25

        private val YEAR_REGEX = Regex("""\b(19\d\d|20\d\d)\b""")
        private val SEASON_EP_REGEX = Regex("""(?i)\b(season\s*\d+|s\d+|part\s*\d+|cour\s*\d+|episode\s*\d+|ep\s*\d+)\b""")
        private val AUDIO_DUB_REGEX = Regex("""(?i)\b(hindi|tamil|telugu|bengali|malayalam|kannada|english|japanese|dual\s*audio|multi\s*audio|multi\s*sub|dubbed|dub|sub|subbed|esub)\b""")
        private val QUALITY_CODEC_REGEX = Regex("""(?i)\b(1080p|720p|480p|2160p|4k|uhd|fhd|hd|web-?dl|web-?rip|hdrip|bluray|brrip|dvdrip|h\.?26[45]|hevc|x26[45]|aac|atmos)\b""")
        private val TAGS_REGEX = Regex("""(?i)\b(complete|batch|remastered|extended|unrated|directors\s*cut)\b""")
        private val BRACKETS_REGEX = Regex("""\[.*?\]|\(.*?\)|<.*?>|\{.*?\}""")
        private val SEPARATORS_REGEX = Regex("""[\-_:|]+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val COMBINING_MARK_REGEX = Regex("""\p{M}""")
        private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}\s]""")
        private val GENERIC_EPISODE_TITLE_REGEX = Regex("""(?i)^(Episode|Épisode)\s*\d+$|^第\d+[話回]$|^\d+$""")

        /**
         * Formats [titles] as a numbered Markdown list under an "Alternative Titles" heading,
         * leaving out blanks, case-insensitive duplicates and [mainTitle]. Returns null if none
         * is left.
         */
        fun formatAlternativeTitles(mainTitle: String, vararg titles: String?): String? {
            val main = mainTitle.trim().lowercase()
            val unique = titles
                .mapNotNull { it?.trim()?.ifBlank { null } }
                .filter { it.lowercase() != main }
                .distinctBy { it.lowercase() }
            if (unique.isEmpty()) return null
            return buildString {
                append("### Alternative Titles")
                unique.forEachIndexed { index, title -> append("\n${index + 1}. $title") }
            }
        }

        /**
         * Formats a show's or a movie's details as a Markdown list under a "Show Details" or
         * "Movie Details" heading. Blank values are left out; returns null if nothing is left.
         */
        fun formatMediaDetails(
            isMovie: Boolean = false,
            directorOrCreator: String? = null,
            networkOrStudio: String? = null,
            runtime: String? = null,
            premiered: String? = null,
            dateRange: String? = null,
            seasonsCount: Int? = null,
            episodesCount: Int? = null,
            status: String? = null,
            contentRating: String? = null,
        ): String? {
            val lines = buildList {
                if (!directorOrCreator.isNullOrBlank()) add("* **${if (isMovie) "Director" else "Creator"}:** $directorOrCreator")
                if (!networkOrStudio.isNullOrBlank()) add("* **${if (isMovie) "Studio" else "Network"}:** $networkOrStudio")
                if (isMovie) {
                    if (!runtime.isNullOrBlank()) add("* **Runtime:** $runtime")
                    if (!dateRange.isNullOrBlank()) add("* **Released:** $dateRange")
                } else {
                    val counts = listOfNotNull(
                        seasonsCount?.takeIf { it > 0 }?.let { "$it Seasons" },
                        episodesCount?.takeIf { it > 0 }?.let { "$it Episodes" },
                    )
                    add("* **Format:** TV Series" + if (counts.isEmpty()) "" else " (${counts.joinToString()})")
                    when {
                        !premiered.isNullOrBlank() && !dateRange.isNullOrBlank() -> add("* **Premiered:** $premiered ($dateRange)")
                        !dateRange.isNullOrBlank() -> add("* **Aired:** $dateRange")
                        !premiered.isNullOrBlank() -> add("* **Premiered:** $premiered")
                    }
                    if (!status.isNullOrBlank()) add("* **Status:** $status")
                }
                if (!contentRating.isNullOrBlank()) add("* **Content Rating:** $contentRating")
            }
            if (lines.isEmpty()) return null
            return (if (isMovie) "### Movie Details\n" else "### Show Details\n") + lines.joinToString("\n")
        }

        /**
         * Formats Markdown links to the entry's pages on MyAnimeList, AniList, IMDb, TMDB, TVDB
         * and AniDB, for the ids given, under a "Database Links" heading. Returns null if no id is
         * given.
         */
        fun formatDatabaseLinks(
            malId: String? = null,
            anilistId: String? = null,
            imdbId: String? = null,
            tmdbId: String? = null,
            tvdbId: String? = null,
            anidbId: String? = null,
            isMovie: Boolean = false,
        ): String? {
            val links = buildList {
                if (!malId.isNullOrBlank()) add("[MyAnimeList](https://myanimelist.net/anime/$malId)")
                if (!anilistId.isNullOrBlank()) add("[AniList](https://anilist.co/anime/$anilistId)")
                if (!imdbId.isNullOrBlank()) add("[IMDb](https://www.imdb.com/title/${if (imdbId.startsWith("tt")) imdbId else "tt$imdbId"})")
                if (!tmdbId.isNullOrBlank()) add("[TMDB](https://www.themoviedb.org/${if (isMovie) "movie" else "tv"}/$tmdbId)")
                if (!tvdbId.isNullOrBlank() && !isMovie) add("[TVDB](https://thetvdb.com/dereferrer/series/$tvdbId)")
                if (!anidbId.isNullOrBlank()) add("[AniDB](https://anidb.net/anime/$anidbId)")
            }
            if (links.isEmpty()) return null
            return "### Database Links\n" + links.joinToString(" • ")
        }

        /**
         * Builds a Markdown description: the banner image, the synopsis, then the given blocks
         * (from [formatAlternativeTitles], [formatMediaDetails] and [formatDatabaseLinks]) after a
         * horizontal rule.
         */
        fun buildStructuredDescription(
            synopsis: String?,
            bannerUrl: String? = null,
            altTitlesBlock: String? = null,
            detailsBlock: String? = null,
            linksBlock: String? = null,
        ): String = buildString {
            if (!bannerUrl.isNullOrBlank()) append("![Banner]($bannerUrl)\n\n")
            if (!synopsis.isNullOrBlank()) append(synopsis.trim())
            val sections = listOfNotNull(altTitlesBlock, detailsBlock, linksBlock)
            if (sections.isNotEmpty()) {
                append("\n\n---\n\n")
                append(sections.joinToString("\n\n"))
            }
        }
    }
}
