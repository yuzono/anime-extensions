package eu.kanade.tachiyomi.animeextension.all.lunar

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.luluextractor.LuluExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidguardextractor.VidGuardExtractor
import eu.kanade.tachiyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.security.MessageDigest

@Source
abstract class Lunar :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(CloudflareInterceptor(network.client))

    private val metadataFetcher by lazy { EpisodeMetadataFetcher(client, json) }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    // ============================== POPULAR ANIME ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val req = GET("$API_BASE/api/animes/vermillion/catalog?sort=POPULARITY_DESC&page=$page&perPage=25", headers)
        client.newCall(req).execute().use { response ->
            val catalog = response.parseAs<VermillionCatalogResponse>(json).data
            val animes = catalog?.items.orEmpty().map { it.toSAnime() }
            AnimesPage(animes, catalog?.hasNextPage == true)
        }
    }

    // ============================== LATEST UPDATES ==============================

    @Volatile
    private var latestNextCursor: String? = null

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (page == 1) latestNextCursor = null
        val cursor = latestNextCursor
        val url = if (page > 1 && !cursor.isNullOrBlank()) {
            "$baseUrl/api/anime/latest-aired?limit=25&cursor=${URLEncoder.encode(cursor, "UTF-8")}"
        } else {
            "$baseUrl/api/anime/latest-aired?limit=25"
        }
        client.newCall(GET(url, headers)).execute().use { response ->
            val latestData = response.parseAs<LatestResponse>(json)
            latestNextCursor = latestData.next_cursor
            val animeList = latestData.data.map { item ->
                SAnime.create().apply {
                    this.url = if (item.anilist_id != null && item.anilist_id > 0) {
                        val slugPart = item.anime_id?.let { "?slug=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
                        "/anime/anilist/${item.anilist_id}$slugPart"
                    } else {
                        "/anime/${item.anime_id}"
                    }
                    title = item.title.orEmpty()
                    thumbnail_url = item.cover
                }
            }
            AnimesPage(animeList, latestData.has_more && !latestData.next_cursor.isNullOrBlank())
        }
    }

    // ============================== SEARCH ANIME ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val params = mutableListOf(
            "page=$page",
            "perPage=25",
        )
        val trimmedQuery = query.trim()
        if (trimmedQuery.isNotEmpty()) {
            params.add("query=${URLEncoder.encode(trimmedQuery, "UTF-8")}")
        }

        val sortFilter = filters.filterIsInstance<Filters.SortFilter>().firstOrNull()?.toUriPart()
        if (!sortFilter.isNullOrBlank()) {
            params.add("sort=$sortFilter")
        }

        val yearFilter = filters.filterIsInstance<Filters.YearFilter>().firstOrNull()?.state?.trim()
        if (!yearFilter.isNullOrBlank()) {
            params.add("year=${URLEncoder.encode(yearFilter, "UTF-8")}")
        }

        val genres = filters.filterIsInstance<Filters.GenreFilter>().firstOrNull()?.getIncluded().orEmpty()
        if (genres.isNotEmpty()) {
            params.add("genres=${URLEncoder.encode(genres.joinToString(","), "UTF-8")}")
        }

        val req = GET("$API_BASE/api/animes/vermillion/catalog?${params.joinToString("&")}", headers)
        client.newCall(req).execute().use { response ->
            val catalog = response.parseAs<VermillionCatalogResponse>(json).data
            val animes = catalog?.items.orEmpty().map { it.toSAnime() }
            AnimesPage(animes, catalog?.hasNextPage == true)
        }
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ============================== ANIME DETAILS & EPISODES ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val detailsDeferred = if (fetchDetails) async { fetchAnimeDetailsInternal(anime) } else null
        val episodesDeferred = if (fetchEpisodes) async { fetchEpisodeListInternal(anime) } else null

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    private fun buildDetailsRequest(anime: SAnime): Request {
        val anilistId = extractAnilistId(anime.url)
        if (anilistId != null) {
            return buildAniListRequest(anilistId = anilistId, queryTitle = null)
        }
        val slug = extractSlug(anime.url)
        return GET("$API_BASE/api/anime/$slug", headers)
    }

    private fun parseAnimeDetailsResponse(response: Response): SAnime {
        val anime = SAnime.create()

        if (response.request.url.host.contains("anilist.co")) {
            val text = response.body.string()
            val meta = parseAniListResponse(text)
            if (meta != null) {
                anime.title = meta.title
                anime.thumbnail_url = meta.cover
                anime.description = meta.description
                anime.genre = meta.genres
                anime.status = meta.status
            }
            anime.initialized = true
            return anime
        }

        val rawSlug = extractSlug(response.request.url.encodedPath)
        val cleanSlug = extractCleanSlug(rawSlug)

        runCatching {
            val res = response.parseAs<AnimeDetailResponse>(json)
            val item = res.data.firstOrNull()
            if (item != null) {
                anime.title = item.title.orEmpty()
                anime.thumbnail_url = item.poster_url
                anime.description = cleanHtml(item.description)
                anime.genre = item.genres.joinToString(", ")
                anime.status = when {
                    item.end_year != null -> SAnime.COMPLETED
                    else -> SAnime.ONGOING
                }
            }
        }

        if (anime.description.isNullOrBlank() && cleanSlug != rawSlug) {
            runCatching {
                val fallbackReq = GET("$API_BASE/api/anime/$cleanSlug", headers)
                client.newCall(fallbackReq).execute().use { fallbackResp ->
                    val res = fallbackResp.parseAs<AnimeDetailResponse>(json)
                    val item = res.data.firstOrNull()
                    if (item != null) {
                        if (anime.title.isBlank()) anime.title = item.title.orEmpty()
                        if (anime.thumbnail_url.isNullOrBlank()) anime.thumbnail_url = item.poster_url
                        if (anime.description.isNullOrBlank()) anime.description = cleanHtml(item.description)
                        if (anime.genre.isNullOrBlank()) anime.genre = item.genres.joinToString(", ")
                        if (anime.status == SAnime.UNKNOWN) {
                            anime.status = when {
                                item.end_year != null -> SAnime.COMPLETED
                                else -> SAnime.ONGOING
                            }
                        }
                    }
                }
            }
        }

        anime.initialized = true
        return anime
    }

    private fun fetchAnimeDetailsInternal(anime: SAnime): SAnime {
        val details = client.newCall(buildDetailsRequest(anime)).execute().use(::parseAnimeDetailsResponse)

        if (details.description.isNullOrBlank() || details.genre.isNullOrBlank() || details.status == SAnime.UNKNOWN) {
            val anilistId = extractAnilistId(anime.url)
            val cleanTitle = details.title.ifBlank {
                anime.title.ifBlank { extractCleanSlug(anime.url).replace("-", " ") }
            }
            val meta = fetchAniListMetadata(anilistId = anilistId, queryTitle = cleanTitle)
            if (meta != null) {
                if (details.title.isBlank()) details.title = meta.title
                if (details.thumbnail_url.isNullOrBlank() && !meta.cover.isNullOrBlank()) details.thumbnail_url = meta.cover
                if (details.description.isNullOrBlank() && !meta.description.isNullOrBlank()) details.description = meta.description
                if (details.genre.isNullOrBlank() && meta.genres.isNotBlank()) details.genre = meta.genres
                if (details.status == SAnime.UNKNOWN) details.status = meta.status
            }
        }

        details.description = cleanHtml(details.description)
        details.initialized = true
        return details
    }

    private fun buildAniListRequest(anilistId: Int?, queryTitle: String?): Request {
        val query = if (anilistId != null) {
            """
            query (${'$'}id: Int) {
                Media(id: ${'$'}id, type: ANIME) {
                    id
                    title { english romaji userPreferred }
                    description(asHtml: false)
                    genres
                    status
                    coverImage { extraLarge large medium }
                }
            }
            """.trimIndent()
        } else {
            """
            query (${'$'}search: String) {
                Media(search: ${'$'}search, type: ANIME) {
                    id
                    title { english romaji userPreferred }
                    description(asHtml: false)
                    genres
                    status
                    coverImage { extraLarge large medium }
                }
            }
            """.trimIndent()
        }

        val variables = JSONObject().apply {
            if (anilistId != null) {
                put("id", anilistId)
            } else {
                put("search", queryTitle.orEmpty())
            }
        }
        val jsonBody = JSONObject().apply {
            put("query", query)
            put("variables", variables)
        }

        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
        val body = jsonBody.toString().toRequestBody(mediaType)
        return POST("https://graphql.anilist.co", headers, body)
    }

    private fun fetchAniListMetadata(anilistId: Int? = null, queryTitle: String? = null): AniListMeta? {
        val req = buildAniListRequest(anilistId, queryTitle)
        return runCatching {
            val text = client.newCall(req).execute().use { it.body.string() }
            parseAniListResponse(text)
        }.getOrNull()
    }

    private fun parseAniListResponse(text: String): AniListMeta? {
        val jsonObj = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val media = jsonObj.optJSONObject("data")?.optJSONObject("Media") ?: return null

        val titleObj = media.optJSONObject("title")
        val englishTitle = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("userPreferred")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("romaji")

        val cleanDesc = cleanHtml(media.optString("description"))

        val genresList = mutableListOf<String>()
        val genresArr = media.optJSONArray("genres")
        if (genresArr != null) {
            for (i in 0 until genresArr.length()) {
                genresList.add(genresArr.getString(i))
            }
        }

        val coverObj = media.optJSONObject("coverImage")
        val cover = coverObj?.optString("extraLarge")?.takeIf { it.isNotBlank() }
            ?: coverObj?.optString("large")?.takeIf { it.isNotBlank() }
            ?: coverObj?.optString("medium")

        val statusVal = when (media.optString("status")) {
            "FINISHED" -> SAnime.COMPLETED
            "RELEASING" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }

        return AniListMeta(
            title = englishTitle.orEmpty(),
            description = cleanDesc,
            genres = genresList.joinToString(", "),
            cover = cover,
            status = statusVal,
        )
    }

    private fun cleanHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        return html
            .replace("<br>", "\n")
            .replace("<br/>", "\n")
            .replace("<br />", "\n")
            .replace(Regex("<.*?>"), "")
            .trim()
    }

    private data class AniListMeta(
        val title: String,
        val description: String?,
        val genres: String,
        val cover: String?,
        val status: Int,
    )

    // ============================ RECOMMENDATIONS ============================

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = false

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val anilistId = extractAnilistId(anime.url)
        val query = if (anilistId != null) {
            """
            query (${'$'}id: Int) {
                Media(id: ${'$'}id, type: ANIME) {
                    recommendations(page: 1, perPage: 12, sort: [RATING_DESC]) {
                        edges {
                            node {
                                mediaRecommendation {
                                    id
                                    title { english romaji }
                                    coverImage { large medium }
                                }
                            }
                        }
                    }
                }
            }
            """.trimIndent()
        } else {
            """
            query (${'$'}search: String) {
                Media(search: ${'$'}search, type: ANIME) {
                    recommendations(page: 1, perPage: 12, sort: [RATING_DESC]) {
                        edges {
                            node {
                                mediaRecommendation {
                                    id
                                    title { english romaji }
                                    coverImage { large medium }
                                }
                            }
                        }
                    }
                }
            }
            """.trimIndent()
        }

        val variables = JSONObject().apply {
            if (anilistId != null) put("id", anilistId) else put("search", anime.title)
        }
        val jsonBody = JSONObject().apply {
            put("query", query)
            put("variables", variables)
        }

        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
        val requestBody = jsonBody.toString().toRequestBody(mediaType)
        val body = client.newCall(POST("https://graphql.anilist.co", headers, requestBody)).execute().use {
            it.body.string()
        }
        val jsonObj = runCatching { JSONObject(body) }.getOrNull() ?: return@withContext emptyList()
        val edges = jsonObj.optJSONObject("data")
            ?.optJSONObject("Media")
            ?.optJSONObject("recommendations")
            ?.optJSONArray("edges") ?: return@withContext emptyList()

        val results = mutableListOf<SAnime>()
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node")
            val media = node?.optJSONObject("mediaRecommendation") ?: continue
            val id = media.optInt("id", 0)
            val titleObj = media.optJSONObject("title")
            val title = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
                ?: titleObj?.optString("romaji")?.takeIf { it.isNotBlank() } ?: continue

            val coverObj = media.optJSONObject("coverImage")
            val cover = coverObj?.optString("large")?.takeIf { it.isNotBlank() }
                ?: coverObj?.optString("medium")

            results.add(
                SAnime.create().apply {
                    url = if (id > 0) {
                        "/anime/anilist/$id"
                    } else {
                        val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                        "/anime/$slug"
                    }
                    this.title = title
                    thumbnail_url = cover
                },
            )
        }
        listOfNotNull(results.takeIf { it.isNotEmpty() }?.let { Related("Recommendations", it) })
    }

    // ============================== EPISODE LIST ==============================

    private fun buildEpisodeListRequest(anime: SAnime): Request {
        val anilistId = extractAnilistId(anime.url)
        val slug = extractSlugParam(anime.url) ?: extractSlug(anime.url).takeIf { anilistId == null }
        val encodedTitle = URLEncoder.encode(anime.title, "UTF-8")
        if (anilistId != null) {
            val slugQuery = slug?.let { "&slug=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            return GET("$API_BASE/api/animes/v2/vermillion/episodes?id=$anilistId$slugQuery&title=$encodedTitle", headers)
        }
        return GET("$API_BASE/api/animes/seasons?slug=$slug&title=$encodedTitle", headers)
    }

    private suspend fun fetchEpisodeListInternal(anime: SAnime): List<SEpisode> {
        val episodes = client.newCall(buildEpisodeListRequest(anime)).execute().use(::parseEpisodeListResponse)
        val loadThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
        val loadTitles = preferences.getBoolean(PREF_LOAD_TITLES_KEY, true)
        val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, true)

        if (!loadThumbnails && !loadTitles && !loadDescriptions) return episodes

        val needsEnrichment = episodes.any {
            (loadThumbnails && it.preview_url.isNullOrEmpty()) ||
                (loadDescriptions && it.summary.isNullOrEmpty()) ||
                (loadTitles && !it.name.contains(" - "))
        }
        if (!needsEnrichment) return episodes

        return runCatching {
            val metadataMap = metadataFetcher.fetch(
                malId = "",
                animeTitle = anime.title,
                fallbackThumbnailUrl = anime.thumbnail_url,
            )
            if (metadataMap.isEmpty()) return episodes

            episodes.map { episode ->
                val num = episode.episode_number.toInt()
                val meta = metadataMap[num] ?: return@map episode
                episode.apply {
                    if (loadThumbnails && !meta.thumbnailUrl.isNullOrEmpty() && (preview_url.isNullOrEmpty() || preview_url!!.contains("SiteTitle"))) {
                        preview_url = meta.thumbnailUrl
                    }
                    if (loadDescriptions && summary.isNullOrEmpty() && !meta.description.isNullOrEmpty()) {
                        summary = meta.description
                    }
                    if (loadTitles && !name.contains(" - ") && !meta.title.isNullOrBlank()) {
                        val seasonPrefix = if (name.startsWith("Season")) name.substringBefore("Episode").trim() + " - " else ""
                        val epPad = num.toString().padStart(2, '0')
                        name = "${seasonPrefix}Ep. $epPad - ${meta.title}"
                    }
                }
            }
        }.getOrDefault(episodes)
    }

    private fun parseEpisodeListResponse(response: Response): List<SEpisode> {
        val url = response.request.url
        val loadThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
        val loadTitles = preferences.getBoolean(PREF_LOAD_TITLES_KEY, true)
        val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, true)

        if (url.encodedPath.contains("/vermillion/episodes")) {
            val anilistId = url.queryParameter("id")?.toIntOrNull()
            val slug = url.queryParameter("slug")
            val vermillionEps = runCatching {
                response.parseAs<VermillionEpisodesResponse>(json).data
            }.getOrDefault(emptyList())

            if (vermillionEps.isNotEmpty()) {
                return vermillionEps.map { ep ->
                    val subIds = ep.subProviders.mapNotNull { it.id?.lowercase() }.distinct()
                    val dubIds = ep.dubProviders.mapNotNull { it.id?.lowercase() }.distinct()
                    val epData = EpisodeData(
                        slug = slug,
                        anilistId = anilistId,
                        season = 1,
                        episode = ep.number,
                        globalEpisode = ep.number,
                        hasSub = ep.hasSub || subIds.isNotEmpty(),
                        hasDub = ep.hasDub || dubIds.isNotEmpty(),
                        subProviders = subIds,
                        dubProviders = dubIds,
                    )
                    val epPad = ep.number.toString().padStart(2, '0')
                    val titleSuffix = if (loadTitles && !ep.title.isNullOrBlank() && ep.title != "Episode ${ep.number}") {
                        " - ${ep.title}"
                    } else {
                        ""
                    }
                    SEpisode.create().apply {
                        this.url = epData.toJsonString(json)
                        name = "Ep. $epPad$titleSuffix"
                        episode_number = ep.number.toFloat()
                        if (loadThumbnails && !ep.img.isNullOrBlank()) {
                            preview_url = ep.img
                        }
                        if (loadDescriptions && !ep.description.isNullOrBlank()) {
                            summary = cleanHtml(ep.description)
                        }
                    }
                }.reversed()
            }
        }

        // Fallback to slug-based seasons/episodes if Vermillion has no episodes
        val rawSlug = url.queryParameter("slug") ?: return emptyList()
        val cleanSlug = extractCleanSlug(rawSlug)
        val titleQuery = url.queryParameter("title").orEmpty()

        val resolvedAnilistId = resolveAnilistIdFromTitle(titleQuery.ifBlank { cleanSlug.replace("-", " ") })
        if (resolvedAnilistId != null) {
            val vEps = runCatching {
                client.newCall(GET("$API_BASE/api/animes/v2/vermillion/episodes?id=$resolvedAnilistId", headers))
                    .execute().use { it.parseAs<VermillionEpisodesResponse>(json).data }
            }.getOrDefault(emptyList())

            if (vEps.isNotEmpty()) {
                return vEps.map { ep ->
                    val subIds = ep.subProviders.mapNotNull { it.id?.lowercase() }.distinct()
                    val dubIds = ep.dubProviders.mapNotNull { it.id?.lowercase() }.distinct()
                    val epData = EpisodeData(
                        slug = rawSlug,
                        anilistId = resolvedAnilistId,
                        season = 1,
                        episode = ep.number,
                        globalEpisode = ep.number,
                        hasSub = ep.hasSub || subIds.isNotEmpty(),
                        hasDub = ep.hasDub || dubIds.isNotEmpty(),
                        subProviders = subIds,
                        dubProviders = dubIds,
                    )
                    val epPad = ep.number.toString().padStart(2, '0')
                    val titleSuffix = if (loadTitles && !ep.title.isNullOrBlank() && ep.title != "Episode ${ep.number}") {
                        " - ${ep.title}"
                    } else {
                        ""
                    }
                    SEpisode.create().apply {
                        this.url = epData.toJsonString(json)
                        name = "Ep. $epPad$titleSuffix"
                        episode_number = ep.number.toFloat()
                        if (loadThumbnails && !ep.img.isNullOrBlank()) preview_url = ep.img
                        if (loadDescriptions && !ep.description.isNullOrBlank()) summary = cleanHtml(ep.description)
                    }
                }.reversed()
            }
        }

        val seasonsCount = runCatching {
            val seasonsData = response.parseAs<SeasonsResponse>(json)
            maxOf(1, seasonsData.seasons)
        }.getOrDefault(1)

        val episodes = mutableListOf<SEpisode>()
        var globalEpisodeNum = 1F

        for (season in 1..seasonsCount) {
            var activeSlug = rawSlug
            var seasonReq = GET("$API_BASE/api/animes/episodes?slug=$activeSlug&season=$season", headers)
            var epCount = runCatching {
                client.newCall(seasonReq).execute().use {
                    it.parseAs<EpisodesCountResponse>(json).episodes
                }
            }.getOrDefault(0)

            if (epCount == 0 && rawSlug != cleanSlug) {
                activeSlug = cleanSlug
                seasonReq = GET("$API_BASE/api/animes/episodes?slug=$activeSlug&season=$season", headers)
                epCount = runCatching {
                    client.newCall(seasonReq).execute().use {
                        it.parseAs<EpisodesCountResponse>(json).episodes
                    }
                }.getOrDefault(0)
            }

            for (ep in 1..epCount) {
                val globalEp = globalEpisodeNum.toInt()
                val epData = EpisodeData(slug = activeSlug, season = season, episode = ep, globalEpisode = globalEp)
                episodes.add(
                    SEpisode.create().apply {
                        this.url = epData.toJsonString(json)
                        name = if (seasonsCount > 1) "Season $season Episode $ep" else "Episode $ep"
                        episode_number = globalEpisodeNum++
                    },
                )
            }
        }

        return episodes.reversed()
    }

    private fun resolveAnilistIdFromTitle(title: String): Int? {
        if (title.isBlank()) return null
        return runCatching {
            val encoded = URLEncoder.encode(title.trim(), "UTF-8")
            val catalog = client.newCall(GET("$API_BASE/api/animes/vermillion/catalog?query=$encoded&page=1&perPage=3", headers))
                .execute().use { it.parseAs<VermillionCatalogResponse>(json).data }
            catalog?.items?.firstOrNull()?.anilistId
        }.getOrNull()
    }

    // ============================== HOSTER LIST (ONE SERVER PER HOST) ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val data = runCatching {
            episode.url.parseAs<EpisodeData>(json)
        }.getOrDefault(EpisodeData(slug = extractSlug(episode.url), season = 1, episode = 1))

        val hosterList = mutableListOf<Hoster>()
        val encodedData = URLEncoder.encode(episode.url, "UTF-8")

        // 1. Lunar (3rdprovider / FlixCloud)
        if (data.anilistId != null || !data.slug.isNullOrBlank()) {
            hosterList.add(Hoster(hosterName = "Lunar", hosterUrl = "lunar|$encodedData"))
        }

        // 2. Vermillion servers (Yuki, Sora, Nero, Zuna, etc.) - one Hoster per server
        val vermillionProviders = (data.subProviders + data.dubProviders).distinct()
        val orderedProviders = VERMILLION_SERVER_ORDER.filter { it in vermillionProviders } +
            vermillionProviders.filter { it !in VERMILLION_SERVER_ORDER }

        for (provider in orderedProviders) {
            val displayName = formatServerName(provider)
            hosterList.add(Hoster(hosterName = displayName, hosterUrl = "vermillion:$provider|$encodedData"))
        }

        // 3. Slug-based German stream hosters (VOE, Vidmoly, Filemoon, etc.) if slug is present
        if (!data.slug.isNullOrBlank()) {
            val cleanSlug = extractCleanSlug(data.slug)
            val epNum = data.episode ?: 1
            val seasonNum = data.season ?: 1
            var streamData = runCatching {
                client.newCall(GET("$API_BASE/api/stream?slug=${data.slug}&season=$seasonNum&episode=$epNum", headers))
                    .execute().use { it.parseAs<StreamResponse>(json) }
            }.getOrNull()

            if ((streamData == null || streamData.episodes.isEmpty()) && cleanSlug != data.slug) {
                streamData = runCatching {
                    client.newCall(GET("$API_BASE/api/stream?slug=$cleanSlug&season=$seasonNum&episode=$epNum", headers))
                        .execute().use { it.parseAs<StreamResponse>(json) }
                }.getOrNull()
            }

            val directProviders = streamData?.episodes?.flatMap { it.hosters }
                .orEmpty()
                .mapNotNull { h ->
                    when (val p = h.hoster?.lowercase()?.trim().orEmpty()) {
                        "" -> null
                        "dood" -> "doodstream"
                        "lulu" -> "luluvdo"
                        "strcloud" -> "streamtape"
                        else -> p
                    }
                }
                .distinct()

            for (provider in directProviders) {
                val displayName = formatServerName(provider)
                hosterList.add(Hoster(hosterName = displayName, hosterUrl = "stream:$provider|$encodedData"))
            }
        }

        val preferredHoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
        hosterList.sortedByDescending { it.hosterName.equals(preferredHoster, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val rawUrl = hoster.hosterUrl
        val prefixPart = rawUrl.substringBefore("|")
        val encodedData = rawUrl.substringAfter("|", "")
        val dataJson = runCatching { java.net.URLDecoder.decode(encodedData, "UTF-8") }.getOrDefault(encodedData)
        val data = runCatching { dataJson.parseAs<EpisodeData>(json) }.getOrNull() ?: return@withContext emptyList()

        when {
            prefixPart == "lunar" -> {
                val epNum = data.globalEpisode ?: data.episode ?: 1
                fetch3rdProviderVideos(
                    anilistId = data.anilistId,
                    slug = data.slug,
                    episode = epNum,
                    showProvider = false,
                )
            }

            prefixPart.startsWith("vermillion:") -> {
                val provider = prefixPart.removePrefix("vermillion:")
                val anilistId = data.anilistId ?: return@withContext emptyList()
                val epNum = data.globalEpisode ?: data.episode ?: 1
                fetchVermillionVideos(
                    anilistId = anilistId,
                    host = provider,
                    episode = epNum,
                    hasSub = data.hasSub && (data.subProviders.isEmpty() || provider in data.subProviders),
                    hasDub = data.hasDub && (data.dubProviders.isEmpty() || provider in data.dubProviders),
                )
            }

            prefixPart.startsWith("stream:") -> {
                val target = prefixPart.removePrefix("stream:")
                val slug = data.slug ?: return@withContext emptyList()
                val season = data.season ?: 1
                val epNum = data.episode ?: 1
                val cleanSlug = extractCleanSlug(slug)

                var streamData = runCatching {
                    client.newCall(GET("$API_BASE/api/stream?slug=$slug&season=$season&episode=$epNum", headers))
                        .execute().use { it.parseAs<StreamResponse>(json) }
                }.getOrNull()

                if ((streamData == null || streamData.episodes.isEmpty()) && cleanSlug != slug) {
                    streamData = runCatching {
                        client.newCall(GET("$API_BASE/api/stream?slug=$cleanSlug&season=$season&episode=$epNum", headers))
                            .execute().use { it.parseAs<StreamResponse>(json) }
                    }.getOrNull()
                }

                val allHosters = streamData?.episodes?.flatMap { it.hosters }.orEmpty()
                val matchingHosters = allHosters.filter {
                    val h = it.hoster.orEmpty().lowercase()
                    h == target || (target == "doodstream" && h == "dood") ||
                        (target == "streamtape" && h == "strcloud") ||
                        (target == "luluvdo" && h == "lulu")
                }

                matchingHosters.parallelCatchingFlatMap { hosterItem ->
                    extractVideoFromHoster(hosterItem, showProvider = false)
                }.sortVideos()
            }

            else -> emptyList()
        }
    }

    // ============================== VERMILLION RESOLVER ==============================

    private fun fetchVermillionVideos(
        anilistId: Int,
        host: String,
        episode: Int,
        hasSub: Boolean,
        hasDub: Boolean,
    ): List<Video> {
        val videos = mutableListOf<Video>()
        val types = buildList {
            if (hasSub) add("sub" to "[Sub] ")
            if (hasDub) add("dub" to "[Dub] ")
            if (isEmpty()) {
                add("sub" to "[Sub] ")
                add("dub" to "[Dub] ")
            }
        }

        for ((type, labelPrefix) in types) {
            runCatching {
                val resp = client.newCall(
                    GET("$API_BASE/api/animes/vermillion/sources?id=$anilistId&host=$host&epNum=$episode&type=$type", headers),
                ).execute().use { it.parseAs<VermillionSourcesResponse>(json) }

                val sourceData = resp.data ?: continue
                val streamHeaders = headers.newBuilder()
                    .removeAll("Origin")
                    .removeAll("Referer")
                    .apply {
                        sourceData.headers.forEach { (k, v) ->
                            if (v.isNotBlank()) set(k, v)
                        }
                    }.build()

                val subtitles = sourceData.subtitles.mapNotNull { sub ->
                    val rawSubUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val label = sub.label?.takeIf { it.isNotBlank() } ?: sub.lang ?: "English"
                    val (finalSubUrl, _) = if (rawSubUrl.contains("lunarx.")) {
                        rawSubUrl to false
                    } else {
                        wrapInUwuProxy(host, rawSubUrl, sourceData.headers["Referer"] ?: sourceData.headers["referer"] ?: "")
                    }
                    Track(finalSubUrl, label)
                }

                val referer = sourceData.headers["Referer"] ?: sourceData.headers["referer"] ?: ""

                for (src in sourceData.sources) {
                    val rawUrl = src.url?.takeIf { it.isNotBlank() } ?: continue
                    val decodedUrl = decodeVermillionUrl(rawUrl, anilistId, episode) ?: continue
                    val (finalUrl, isProxied) = wrapInUwuProxy(host, decodedUrl, referer)
                    val effectiveHeaders = if (isProxied) headers else streamHeaders
                    val effectiveReferer = if (isProxied) baseUrl else referer

                    if (src.isM3U8 || decodedUrl.contains(".m3u8") || src.type?.contains("mpegurl", ignoreCase = true) == true) {
                        videos.addAll(
                            playlistUtils.extractFromHls(
                                playlistUrl = finalUrl,
                                referer = effectiveReferer,
                                masterHeaders = effectiveHeaders,
                                videoHeaders = effectiveHeaders,
                                videoNameGen = { q -> "$labelPrefix$q" },
                                subtitleList = subtitles,
                            ),
                        )
                    } else {
                        val quality = src.quality?.takeIf { it.isNotBlank() } ?: "Auto"
                        videos.add(
                            Video(
                                videoUrl = finalUrl,
                                videoTitle = "$labelPrefix$quality",
                                headers = effectiveHeaders,
                                subtitleTracks = subtitles,
                            ),
                        )
                    }
                }
            }
        }

        return videos.sortVideos()
    }

    private fun wrapInUwuProxy(host: String, url: String, referer: String): Pair<String, Boolean> {
        if (url.contains("/uwu/")) return url to true
        val rewritten = url.replace(LOSTPROJECT_REGEX, "://mjmff.mysubsplay.com/")
        val forcedRef = UWU_FORCE_DOMAINS.firstOrNull { (domain, _) -> rewritten.contains(domain) }?.second
        val shouldProxy = forcedRef != null || host in UWU_PROXY_HOSTS
        if (!shouldProxy) return rewritten to false

        val effectiveRef = forcedRef ?: referer.ifBlank { HOST_DEFAULT_REFERERS[host].orEmpty() }
        val payload = (rewritten + "\u0000" + effectiveRef).toByteArray(Charsets.UTF_8)
        val key = UWU_KEY.toByteArray(Charsets.UTF_8)
        val enc = ByteArray(payload.size) { i ->
            (payload[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        val token = Base64.encodeToString(enc, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "$CLUSTER_BASE/uwu/$token" to true
    }

    @Volatile
    private var cachedRctxKeys: Pair<String, String>? = null

    private fun extractRctxKeysFromPage(pageUrl: String): Pair<String, String>? {
        val html = runCatching {
            client.newCall(GET(pageUrl, headers)).execute().use { it.body.string() }
        }.getOrNull() ?: return null

        val fullPayload = extractNextFPayloads(html)
        for (match in RCTX_CANDIDATE_REGEX.findAll(fullPayload)) {
            val candidate = match.groupValues[0]
            if (!HEX_VALUE_REGEX.containsMatchIn(candidate)) continue
            val obj = runCatching { JSONObject(candidate) }.getOrNull() ?: continue
            val decoded = decodeRctxKeys(obj)
            if (decoded != null) return decoded
        }
        return null
    }

    private fun extractNextFPayloads(html: String): String {
        val marker = """self.__next_f.push([1,""""
        val sb = StringBuilder()
        var idx = 0
        while (true) {
            val pos = html.indexOf(marker, idx)
            if (pos == -1) break
            val start = pos + marker.length
            var i = start
            while (i < html.length) {
                val c = html[i]
                if (c == '\\') {
                    i = minOf(i + 2, html.length)
                    continue
                }
                if (c == '"') break
                i++
            }
            if (i > start) {
                sb.append(unescapeJsonString(html.substring(start, i)))
            }
            idx = i + 1
        }
        return sb.toString()
    }

    private fun getVermillionKeys(anilistId: Int = 97938, episode: Int = 1, forceRefresh: Boolean = false): Pair<String, String>? {
        if (!forceRefresh) {
            cachedRctxKeys?.let { return it }
        }
        val candidates = listOf(
            "$baseUrl/anime/$anilistId/1/$episode",
            "$baseUrl/anime/97938/1/1",
        ).distinct()

        for (pageUrl in candidates) {
            val decoded = extractRctxKeysFromPage(pageUrl)
            if (decoded != null) {
                cachedRctxKeys = decoded
                return decoded
            }
        }
        return null
    }

    private fun decodeVermillionUrl(encoded: String, anilistId: Int = 97938, episode: Int = 1): String? {
        if (encoded.startsWith("http://") || encoded.startsWith("https://")) return encoded

        for (forceRefresh in listOf(false, true)) {
            val (axis, pitch) = getVermillionKeys(anilistId, episode, forceRefresh) ?: continue
            val key = blendKeys(axis, pitch)
            if (key.isEmpty()) continue

            val raw = runCatching {
                Base64.decode(encoded.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
            }.getOrNull() ?: continue

            val out = ByteArray(raw.size)
            for (i in raw.indices) {
                out[i] = (raw[i].toInt() xor key[i % key.size]).toByte()
            }
            val decoded = String(out, Charsets.UTF_8)
            if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
                return decoded
            }
        }
        return null
    }

    private fun blendKeys(axis: String, pitch: String): IntArray {
        if (axis.isEmpty() || pitch.isEmpty()) return IntArray(0)
        val sha = MessageDigest.getInstance("SHA-256")
            .digest((axis + "\u0001" + pitch).toByteArray(Charsets.ISO_8859_1))
        val len = maxOf(axis.length, pitch.length)
        return IntArray(len) { i ->
            val a = axis[i % axis.length].code
            val p = pitch[i % pitch.length].code
            val h = sha[i % 32].toInt() and 0xFF
            (a xor p xor h xor ((83 * i + 29) and 0xFF)) and 0xFF
        }
    }

    private fun decodeRctxKeys(props: JSONObject): Pair<String, String>? {
        val keys = props.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = props.optString(k, "")
            if (v.isEmpty()) continue
            val raw = runCatching { Base64.decode(v.reversed(), Base64.DEFAULT) }.getOrNull() ?: continue
            val keystream = mutableListOf<Int>()
            var blockIdx = 0
            val sha = MessageDigest.getInstance("SHA-256")
            while (keystream.size < raw.size) {
                val digest = sha.digest("$RCTX_SALT|$k|$blockIdx".toByteArray(Charsets.UTF_8))
                for (b in digest) keystream.add(b.toInt() and 0xFF)
                blockIdx++
            }
            val decChars = CharArray(raw.size) { idx ->
                ((raw[idx].toInt() and 0xFF) xor keystream[idx]).toChar()
            }
            val parts = String(decChars).split("|")
            if (parts.size != 6 || parts[0] != RCTX_TAG) continue

            val seed = parts[1].toIntOrNull(16) ?: continue
            val a = parts[2].toIntOrNull(16) ?: continue
            val b = parts[3].toIntOrNull(16) ?: continue
            val progStr = parts[4]
            if (progStr.isEmpty() || progStr.length % 3 != 0) continue

            val prog = mutableListOf<Pair<Int, Int>>()
            var validProg = true
            for (i in progStr.indices step 3) {
                val op = progStr.substring(i, i + 1).toIntOrNull(16)
                val arg = progStr.substring(i + 1, i + 3).toIntOrNull(16)
                if (op == null || arg == null || op > 7) {
                    validProg = false
                    break
                }
                prog.add(op to arg)
            }
            if (!validProg) continue

            val names = parts[5].split(".").filter { it.isNotEmpty() }
            if (names.isEmpty()) continue
            val hexStr = names.joinToString("") { props.optString(it, "") }
            if (hexStr.length < 2 || hexStr.length % 2 != 0) continue

            val out = IntArray(hexStr.length / 2)
            var state = seed and 0xFF
            var prev = 0
            var validHex = true
            for (idx in out.indices) {
                val cur = hexStr.substring(idx * 2, idx * 2 + 2).toIntOrNull(16)
                if (cur == null) {
                    validHex = false
                    break
                }
                state = (state * a + b) and 0xFF
                var x = (cur xor prev) and 0xFF
                for (pIdx in prog.indices.reversed()) {
                    val (op, arg) = prog[pIdx]
                    x = when (op) {
                        0 -> x xor arg

                        1 -> x - arg

                        2 -> {
                            val sh = (arg and 7).let { if (it == 0) 1 else it }
                            ((x and 0xFF) ushr sh) or ((x and 0xFF) shl (8 - sh))
                        }

                        3 -> ((x and 15) shl 4) or ((x and 0xFF) ushr 4)

                        4 -> x xor state

                        5 -> x xor ((idx * (1 or arg) + arg) and 0xFF)

                        6 -> x.inv()

                        else -> arg - x
                    } and 0xFF
                }
                out[idx] = x
                prev = cur
            }
            if (!validHex || out.size < 7) continue
            if (out[0] != RCTX_MAGIC[0] || out[1] != RCTX_MAGIC[1] || out[2] != RCTX_MAGIC[2]) continue
            val l1 = (out[3] shl 8) or out[4]
            val l2 = (out[5] shl 8) or out[6]
            if (l1 <= 0 || l2 <= 0 || 7 + l1 + l2 > out.size) continue

            val axis = String(CharArray(l1) { out[7 + it].toChar() })
            val pitch = String(CharArray(l2) { out[7 + l1 + it].toChar() })
            return axis to pitch
        }
        return null
    }

    private fun unescapeJsonString(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    '"' -> sb.append('"')

                    '\\' -> sb.append('\\')

                    '/' -> sb.append('/')

                    'n' -> sb.append('\n')

                    'r' -> sb.append('\r')

                    't' -> sb.append('\t')

                    'u' -> {
                        if (i + 5 < s.length) {
                            val hex = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (hex != null) {
                                sb.append(hex.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(c).append(next)
                    }

                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    // ============================== FLIX PROXY & 3RD PROVIDER (LUNAR) ==============================

    @Volatile
    private var flixProxyServer: FlixProxyServer? = null

    @Synchronized
    private fun getFlixProxyServer(headers: Headers, segmentMask: ByteArray): FlixProxyServer {
        if (flixProxyServer == null || !flixProxyServer!!.isAlive) {
            flixProxyServer?.stop()
            flixProxyServer = FlixProxyServer(headers, segmentMask)
            flixProxyServer!!.start()
        } else {
            flixProxyServer!!.updateSegmentMask(segmentMask)
        }
        return flixProxyServer!!
    }

    private fun loadSavedXorMask(): ByteArray? {
        val savedStr = preferences.getString("flixcloud_xor_mask", null) ?: return null
        return try {
            savedStr.split(",").map { it.trim().toInt().toByte() }.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun saveXorMask(mask: ByteArray) {
        val maskStr = mask.joinToString(",") { (it.toInt() and 0xFF).toString() }
        preferences.edit().putString("flixcloud_xor_mask", maskStr).apply()
    }

    private fun fetch3rdProviderVideos(
        anilistId: Int? = null,
        slug: String? = null,
        episode: Int,
        showProvider: Boolean = false,
    ): List<Video> {
        val videos = mutableListOf<Video>()

        if (anilistId != null) {
            runCatching {
                val directUrl = "$API_BASE/api/3rdprovider?anilist=$anilistId&episode=$episode&m3u8=true&a=0&audio=sub"
                val streamData = client.newCall(GET(directUrl, headers)).execute().use {
                    it.parseAs<ThirdPartyM3u8Response>(json).streamData
                } ?: return@runCatching
                val rawM3u8 = streamData.m3u8Url?.takeIf { it.isNotBlank() } ?: return@runCatching
                val decodedM3u8 = decodeVermillionUrl(rawM3u8, anilistId, episode) ?: return@runCatching

                val subtitleTracks = streamData.subtitles.mapNotNull { sub ->
                    val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val label = sub.title?.takeIf { it.isNotBlank() }
                        ?: sub.languageName?.takeIf { it.isNotBlank() }
                        ?: sub.language
                        ?: "English"
                    Track(subUrl, label)
                }

                val prefix = when {
                    streamData.hasDub && showProvider -> "[Dual] [Lunar] "
                    streamData.hasDub -> "[Dual] "
                    showProvider -> "[Sub] [Lunar] "
                    else -> "[Sub] "
                }

                val directVideos = playlistUtils.extractFromHls(
                    playlistUrl = decodedM3u8,
                    referer = "$baseUrl/",
                    masterHeaders = headers,
                    videoHeaders = headers,
                    videoNameGen = { q -> prefix + q },
                    subtitleList = subtitleTracks,
                )

                val thumbnailVtt = streamData.thumbnailsVttUrl?.takeIf { it.isNotBlank() }
                videos.addAll(
                    if (thumbnailVtt != null) {
                        directVideos.map { it.copy(internalData = "$THUMBNAILS_PREFIX$thumbnailVtt") }
                    } else {
                        directVideos
                    },
                )
            }
            if (videos.isNotEmpty()) {
                return videos.sortVideos()
            }
        }

        fun tryFetchUrl(url: String) {
            val thirdData = client.newCall(GET(url, headers)).execute().use {
                it.parseAs<ThirdPartyResponse>(json)
            }
            for (item in thirdData.data) {
                val playerUrl = item.player_url.orEmpty()
                if (playerUrl.isBlank()) continue
                val serverName = when (item.server?.lowercase()) {
                    "sv-1" -> "Lunar 1"
                    "sv-2" -> "Lunar 2"
                    null -> "Lunar"
                    else -> item.server
                }
                val audio = item.audio?.lowercase() ?: "dual"

                if (playerUrl.contains("flixcloud") || playerUrl.contains("megacloud") || playerUrl.contains("/e/")) {
                    val flixVideos = extractFlixCloud(playerUrl, serverName, audio, showProvider)
                    if (flixVideos.isNotEmpty()) {
                        videos.addAll(flixVideos)
                        continue
                    }
                }

                when (audio) {
                    "dual" -> {
                        val dubPrefix = if (showProvider) "[Dub] [$serverName] " else "[Dub] "
                        val subPrefix = if (showProvider) "[Sub] [$serverName] " else "[Sub] "
                        when {
                            playerUrl.contains(".m3u8") -> {
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> dubPrefix + q }))
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> subPrefix + q }))
                            }

                            else -> {
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = dubPrefix))
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = subPrefix))
                            }
                        }
                    }

                    "dub" -> {
                        val prefix = if (showProvider) "[Dub] [$serverName] " else "[Dub] "
                        when {
                            playerUrl.contains(".m3u8") -> videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            else -> videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                        }
                    }

                    "hsub" -> {
                        val prefix = if (showProvider) "[HSub] [$serverName] " else "[HSub] "
                        when {
                            playerUrl.contains(".m3u8") -> videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            else -> videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                        }
                    }

                    else -> {
                        val prefix = if (showProvider) "[Sub] [$serverName] " else "[Sub] "
                        when {
                            playerUrl.contains(".m3u8") -> videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            else -> videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                        }
                    }
                }
            }
        }

        if (anilistId != null) {
            runCatching { tryFetchUrl("$API_BASE/api/3rdprovider?anilist=$anilistId&episode=$episode&autoplay=true") }
        }
        if (videos.isEmpty() && !slug.isNullOrBlank()) {
            runCatching { tryFetchUrl("$API_BASE/api/3rdprovider?slug=$slug&episode=$episode&autoplay=true") }
            val cleanSlug = extractCleanSlug(slug)
            if (videos.isEmpty() && cleanSlug != slug) {
                runCatching { tryFetchUrl("$API_BASE/api/3rdprovider?slug=$cleanSlug&episode=$episode&autoplay=true") }
            }
        }

        return videos.sortVideos()
    }

    private fun extractFlixCloud(
        playerUrl: String,
        serverName: String,
        audio: String,
        showProvider: Boolean,
    ): List<Video> {
        val flixHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()

        val decHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .build()

        return runCatching {
            val html = client.newCall(GET(playerUrl, flixHeaders)).execute().use { it.body.string() }

            val hardcodedFallback = listOf(
                157, 42, 241, 71, 179, 142, 92, 112,
                166, 25, 228, 59, 216, 98, 15, 197,
            ).map { it.toByte() }.toByteArray()

            var xorMask: ByteArray? = null
            val scriptPath = HLS_SCRIPT_REGEX.find(html)?.groupValues?.get(1)
            if (scriptPath != null) {
                val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "${FlixProxyServer.FLIX_CLOUD_URL}$scriptPath"
                runCatching {
                    val jsContent = client.newCall(GET(scriptUrl, flixHeaders)).execute().use { it.body.string() }
                    xorMask = XOR_MASK_REGEX.find(jsContent)?.groupValues?.get(1)
                        ?.split(",")
                        ?.map { it.trim().toInt().toByte() }
                        ?.toByteArray()
                }
            }

            if (xorMask != null) {
                saveXorMask(xorMask!!)
            } else {
                xorMask = loadSavedXorMask() ?: hardcodedFallback
            }

            val dataMatch = EMBED_DATA_REGEX.find(html) ?: return emptyList()
            val rawJson = json5ToJson(dataMatch.groupValues[1])

            val embedDataDto = runCatching {
                json.decodeFromString<FlixcloudEmbedDataDto>(rawJson)
            }.getOrDefault(FlixcloudEmbedDataDto())

            val server = getFlixProxyServer(headers, xorMask!!)

            val subtitleTracks = embedDataDto.subtitles
                ?.mapNotNull { sub ->
                    val subUrl = sub.url ?: return@mapNotNull null
                    val proxiedSubUrl = server.createSubtitleUrl(subUrl)
                    Track(proxiedSubUrl, sub.language ?: "Unknown")
                } ?: emptyList()

            val embedData = runCatching {
                val obj = json.parseToJsonElement(rawJson).jsonObject.toMutableMap()
                obj.remove("subtitles")
                obj.remove("intro_chapter")
                obj.remove("outro_chapter")
                JsonObject(obj).toString()
            }.getOrDefault(rawJson)

            val tokenPayload = """{"data":$embedData}"""
            val tokenDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=token")
                    .post(tokenPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { it.parseAs<DecFlixCloudTokenResponseDto>(json) }

            if (tokenDto.status != 200 || tokenDto.result == null) return emptyList()

            val m3u8Body = client.newCall(
                GET("${FlixProxyServer.FLIX_CLOUD_URL}/api/m3u8/${tokenDto.result.token}", flixHeaders),
            ).execute().use { it.body.string() }

            val m3u8JsonElement = json.parseToJsonElement(m3u8Body)

            val streamPayload = buildJsonObject {
                putJsonObject("data") {
                    put("context", tokenDto.result.context)
                    put("stream_response", m3u8JsonElement.jsonObject)
                }
            }.toString()

            val streamDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=stream")
                    .post(streamPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { it.parseAs<DecFlixCloudStreamResponseDto>(json) }

            if (streamDto.status != 200 || streamDto.result == null) return emptyList()

            val streamUrl = streamDto.result.stream
            val wPayload = streamDto.result.context["w_payload"]?.jsonPrimitive?.content ?: return emptyList()

            val localManifestUrl = server.createProxyUrl(streamUrl, wPayload)

            val videoList = mutableListOf<Video>()
            val audioLower = audio.lowercase()

            when {
                audioLower.contains("dual") -> {
                    val dubPrefix = if (showProvider) "[Dub] [$serverName] " else "[Dub] "
                    val subPrefix = if (showProvider) "[Sub] [$serverName] " else "[Sub] "

                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> dubPrefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> subPrefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                audioLower.contains("dub") -> {
                    val prefix = if (showProvider) "[Dub] [$serverName] " else "[Dub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                audioLower.contains("hsub") -> {
                    val prefix = if (showProvider) "[HSub] [$serverName] " else "[HSub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                else -> {
                    val prefix = if (showProvider) "[Sub] [$serverName] " else "[Sub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }
            }

            val thumbnailVtt = embedDataDto.thumbnailsVtt?.takeIf { it.isNotBlank() }
            if (thumbnailVtt != null) {
                videoList.map { it.copy(internalData = "$THUMBNAILS_PREFIX$thumbnailVtt") }
            } else {
                videoList
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val vttUrl = video.internalData
            .takeIf { it.startsWith(THUMBNAILS_PREFIX) }
            ?.removePrefix(THUMBNAILS_PREFIX)
            ?.toHttpUrlOrNull()
            ?: return null
        val flixHeaders = headers.newBuilder()
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()
        val vttBody = client.get(vttUrl, flixHeaders).use { it.body.string() }
        val imageBase = vttUrl.newBuilder().addPathSegment("").build()
        return VideoThumbnails.fromVtt(vttBody, imageBase, flixHeaders)
    }

    private fun json5ToJson(input: String): String {
        val out = StringBuilder(input.length + 64)
        var i = 0
        val n = input.length
        var expectKeyOrClose = false

        while (i < n) {
            val c = input[i]
            when {
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val sc = input[i]
                        out.append(sc)
                        i++
                        if (sc == '\\' && i < n) {
                            out.append(input[i])
                            i++
                        } else if (sc == '"') {
                            break
                        }
                    }
                    expectKeyOrClose = false
                }

                c == '\'' -> {
                    out.append('"')
                    i++
                    while (i < n) {
                        val sc = input[i]
                        if (sc == '\\' && i + 1 < n) {
                            val next = input[i + 1]
                            if (next == '\'') out.append('\'') else out.append(sc).append(next)
                            i += 2
                        } else if (sc == '\'') {
                            i++
                            break
                        } else if (sc == '"') {
                            out.append("\\\"")
                            i++
                        } else {
                            out.append(sc)
                            i++
                        }
                    }
                    out.append('"')
                    expectKeyOrClose = false
                }

                c == '{' || c == ',' -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = true
                }

                c.isWhitespace() -> {
                    out.append(c)
                    i++
                }

                input.startsWith("void 0", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 6 >= n || !input[i + 6].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 6
                    expectKeyOrClose = false
                }

                input.startsWith("undefined", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 9 >= n || !input[i + 9].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 9
                    expectKeyOrClose = false
                }

                expectKeyOrClose && (c.isLetterOrDigit() || c == '_' || c == '$') -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_' || input[i] == '$')) {
                        i++
                    }
                    val ident = input.substring(start, i)
                    var j = i
                    while (j < n && input[j].isWhitespace()) j++
                    if (j < n && input[j] == ':') {
                        out.append('"').append(ident).append('"')
                    } else {
                        out.append(ident)
                    }
                    expectKeyOrClose = false
                }

                else -> {
                    out.append(c)
                    i++
                    if (c == '}' || c == ']') expectKeyOrClose = false
                }
            }
        }
        return out.toString().replace(JSON5_TRAILING_COMMA_REGEX, "$1")
    }

    private suspend fun extractVideoFromHoster(hosterItem: HosterItem, showProvider: Boolean = true): List<Video> {
        val rawHoster = hosterItem.hoster.orEmpty().trim().lowercase()
        val lang = hosterItem.language.orEmpty().lowercase()
        val uri = hosterItem.redirect_uri.orEmpty()
        if (uri.isBlank()) return emptyList()

        val typeTag = when {
            lang.contains("hsub") -> "[HSub]"
            lang.contains("dub") -> "[Dub]"
            else -> "[Sub]"
        }

        val langTag = when {
            lang.startsWith("eng") || lang == "en" -> "English"
            lang.startsWith("ger") || lang == "de" -> "German"
            lang.startsWith("jap") || lang == "ja" -> "Japanese"
            else -> lang.uppercase()
        }

        val hosterDisplayName = formatServerName(rawHoster)
        val prefix = if (showProvider) {
            "$typeTag [$hosterDisplayName] "
        } else {
            "[$langTag - ${typeTag.removeSurrounding("[", "]")}] "
        }

        return when {
            rawHoster == "vidmoly" || uri.contains("vidmoly") -> vidMolyExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "voe" || uri.contains("voe.") -> voeExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "filemoon" || uri.contains("filemoon") -> filemoonExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "doodstream" || rawHoster == "dood" || uri.contains("dood") || uri.contains("ds2play") || uri.contains("bysezejataos") ->
                doodExtractor.videosFromUrl(uri, quality = "${prefix}DoodStream")

            rawHoster == "streamtape" || uri.contains("streamtape") ->
                streamTapeExtractor.videosFromUrl(uri, quality = "${prefix}StreamTape")

            rawHoster == "luluvdo" || rawHoster == "lulu" || uri.contains("luluvdo") ->
                luluExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "streamwish" || uri.contains("streamwish") || uri.contains("wishembed") || uri.contains("swish") ->
                streamWishExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "vidguard" || uri.contains("vidguard") || uri.contains("vgfplay") || uri.contains("vembed") ->
                vidGuardExtractor.videosFromUrl(uri, prefix = prefix)

            rawHoster == "flixcloud" || rawHoster == "megacloud" || uri.contains("flixcloud") || uri.contains("megacloud") -> {
                val flixVids = extractFlixCloud(uri, hosterDisplayName, lang, showProvider)
                if (flixVids.isNotEmpty()) flixVids else universalExtractor.videosFromUrl(uri, headers, prefix = prefix)
            }

            uri.contains(".m3u8") -> playlistUtils.extractFromHls(uri, videoNameGen = { q -> prefix + q })

            else -> universalExtractor.videosFromUrl(uri, headers, prefix = prefix)
        }
    }

    // ============================== PREFERENCES & SORTING ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT).orEmpty().lowercase()
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT).orEmpty()

        return sortedWith(
            compareByDescending<Video> { video ->
                val q = video.videoTitle.lowercase()
                when {
                    preferredType.isNotBlank() && (q.contains("[$preferredType") || q.contains("- $preferredType]")) -> 1
                    else -> 0
                }
            }.thenByDescending { video ->
                when {
                    preferredQuality.isNotBlank() && video.videoTitle.contains(preferredQuality) -> 1
                    else -> 0
                }
            },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_TYPE_KEY
            title = "Preferred Audio / Stream Type"
            entries = arrayOf("Sub (Subbed)", "Dub (Dubbed)", "HSub (Hardsub)")
            entryValues = arrayOf("sub", "dub", "hsub")
            setDefaultValue(PREF_TYPE_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = "Preferred Server / Hoster"
            entries = arrayOf("Lunar", "Yuki", "Sora", "Nero", "Zuna", "Beep", "Kami", "VOE", "Vidmoly", "Filemoon", "DoodStream", "StreamTape")
            entryValues = arrayOf("Lunar", "Yuki", "Sora", "Nero", "Zuna", "Beep", "Kami", "VOE", "Vidmoly", "Filemoon", "DoodStream", "StreamTape")
            setDefaultValue(PREF_HOSTER_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_THUMBNAILS_KEY
            title = "Show episode thumbnails"
            summary = "Display high quality episode thumbnail images in episode list"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_LOAD_DESCRIPTIONS_KEY
            title = "Load episode summaries (spoilers)"
            summary = "Fetch and show episode descriptions in the episode info"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_LOAD_TITLES_KEY
            title = "Load episode titles"
            summary = "Fetch canonical episode titles from metadata service"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================== UTILITIES & DTOS ==============================

    private fun VermillionCatalogItem.toSAnime(): SAnime = SAnime.create().apply {
        url = "/anime/anilist/$anilistId"
        title = titleEnglish?.takeIf { it.isNotBlank() } ?: titleRomaji.orEmpty()
        thumbnail_url = coverImage?.extraLarge?.takeIf { it.isNotBlank() }
            ?: coverImage?.large?.takeIf { it.isNotBlank() }
            ?: coverImage?.medium
        genre = genres.joinToString(", ")
        status = when (this@toSAnime.status) {
            "FINISHED" -> SAnime.COMPLETED
            "RELEASING" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private fun extractAnilistId(url: String): Int? {
        val match = Regex("""/anime/anilist/(\d+)""").find(url) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun extractSlugParam(url: String): String? {
        val match = Regex("""[?&]slug=([^&#]+)""").find(url) ?: return null
        return runCatching { java.net.URLDecoder.decode(match.groupValues[1], "UTF-8") }.getOrNull()
    }

    private fun extractSlug(url: String): String = url.removePrefix("/anime/")
        .removePrefix("/")
        .substringBefore("?")
        .substringBefore("#")

    private fun extractCleanSlug(urlOrSlug: String): String {
        val slug = extractSlug(urlOrSlug)
        return slug.replace(Regex("-[a-z0-9]{6}$"), "")
    }

    private fun formatServerName(raw: String): String = when (raw.lowercase()) {
        "voe" -> "VOE"
        "vidmoly" -> "Vidmoly"
        "filemoon" -> "Filemoon"
        "doodstream", "dood" -> "DoodStream"
        "streamtape", "strcloud" -> "StreamTape"
        "luluvdo", "lulu" -> "LuluStream"
        "streamwish" -> "StreamWish"
        "vidguard" -> "Vidguard"
        "videzz" -> "Videzz"
        else -> raw.replaceFirstChar { it.uppercase() }.ifBlank { "Stream" }
    }

    companion object {
        private const val API_BASE = "https://api.lunarx.cz"
        private const val CLUSTER_BASE = "https://cluster.lunarx.cz"
        private const val UWU_KEY = "10b06cdc1ca48c9fb0b94af97cc040cf"
        private const val RCTX_SALT = "29070f6aa2c8022d13a455b33388add2"
        private const val RCTX_TAG = "fq90508r"
        private val RCTX_MAGIC = intArrayOf(206, 100, 66)

        private val VERMILLION_SERVER_ORDER = listOf(
            "yuki", "sora", "nero", "zuna", "beep", "kami", "mizu", "zone", "doki", "nuri", "neko", "ozzy", "vanity", "miku", "kiwi",
        )

        private val UWU_PROXY_HOSTS = setOf("yuki", "vanity", "kami", "zone", "ozzy", "zuna")
        private val UWU_FORCE_DOMAINS = listOf(
            ".mysubsplay.com/" to "https://megaplay.buzz/",
            ".krussdomi.com/" to "https://krussdomi.com/",
        )
        private val HOST_DEFAULT_REFERERS = mapOf(
            "yuki" to "https://megaplay.buzz/",
            "beep" to "https://kwik.cx/",
            "uwu" to "https://kwik.cx/",
            "akane" to "https://dotstream.buzz/",
            "vanity" to "https://vidwish.live/",
            "miku" to "https://megacloud.bloggy.click",
            "ozzy" to "https://animekai.to",
            "sora" to "https://krussdomi.com",
            "kiwi" to "https://krussdomi.com",
        )
        private val LOSTPROJECT_REGEX = Regex(""":[/]{2}[a-z0-9]+\.lostproject\.club/""", RegexOption.IGNORE_CASE)

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_DEFAULT = "sub"

        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "Lunar"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_LOAD_DESCRIPTIONS_KEY = "pref_load_descriptions"
        private const val PREF_LOAD_TITLES_KEY = "pref_load_titles"
        private const val THUMBNAILS_PREFIX = "thumbnails:"

        private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
        private val JSON5_TRAILING_COMMA_REGEX = Regex(""",\s*([}\]])""")
        private val HLS_SCRIPT_REGEX = Regex("""href="([^"]*hls\.js[^"]*)"""")
        private val XOR_MASK_REGEX = Regex("""for\(var f=\[(\d{1,3}(?:,\d{1,3}){15})]""")
        private val RCTX_CANDIDATE_REGEX = Regex("""\{[^{}]{50,16000}\}""")
        private val HEX_VALUE_REGEX = Regex(""""[0-9a-f]{32,}"""")
    }

    @Serializable
    data class VermillionCatalogResponse(
        val data: VermillionCatalogData? = null,
    )

    @Serializable
    data class VermillionCatalogData(
        val currentPage: Int = 1,
        val hasNextPage: Boolean = false,
        val items: List<VermillionCatalogItem> = emptyList(),
    )

    @Serializable
    data class VermillionCatalogItem(
        val anilistId: Int = 0,
        val titleEnglish: String? = null,
        val titleRomaji: String? = null,
        val coverImage: VermillionCoverImage? = null,
        val genres: List<String> = emptyList(),
        val status: String? = null,
    )

    @Serializable
    data class VermillionCoverImage(
        val extraLarge: String? = null,
        val large: String? = null,
        val medium: String? = null,
    )

    @Serializable
    data class VermillionEpisodesResponse(
        val data: List<VermillionEpisodeItem> = emptyList(),
    )

    @Serializable
    data class VermillionEpisodeItem(
        val number: Int = 1,
        val title: String? = null,
        val description: String? = null,
        val img: String? = null,
        val hasSub: Boolean = false,
        val hasDub: Boolean = false,
        val subProviders: List<VermillionProviderItem> = emptyList(),
        val dubProviders: List<VermillionProviderItem> = emptyList(),
    )

    @Serializable
    data class VermillionProviderItem(
        val id: String? = null,
        val default: Boolean = false,
    )

    @Serializable
    data class VermillionSourcesResponse(
        val data: VermillionSourcesData? = null,
    )

    @Serializable
    data class VermillionSourcesData(
        val headers: Map<String, String> = emptyMap(),
        val sources: List<VermillionSourceUrl> = emptyList(),
        val subtitles: List<VermillionSubtitleItem> = emptyList(),
    )

    @Serializable
    data class VermillionSourceUrl(
        val url: String? = null,
        val quality: String? = null,
        val type: String? = null,
        val isM3U8: Boolean = false,
    )

    @Serializable
    data class VermillionSubtitleItem(
        val url: String? = null,
        val lang: String? = null,
        val label: String? = null,
    )

    @Serializable
    data class LatestResponse(
        val data: List<LatestAnimeItem> = emptyList(),
        val has_more: Boolean = false,
        val next_cursor: String? = null,
    )

    @Serializable
    data class LatestAnimeItem(
        val anime_id: String? = null,
        val anilist_id: Int? = null,
        val title: String? = null,
        val cover: String? = null,
    )

    @Serializable
    data class AnimeDetailResponse(
        val data: List<AnimeDetailItem> = emptyList(),
    )

    @Serializable
    data class AnimeDetailItem(
        val slug: String? = null,
        val title: String? = null,
        val poster_url: String? = null,
        val description: String? = null,
        val genres: List<String> = emptyList(),
        val end_year: Int? = null,
    )

    @Serializable
    data class SeasonsResponse(
        val seasons: Int = 1,
    )

    @Serializable
    data class EpisodesCountResponse(
        val episodes: Int = 0,
    )

    @Serializable
    data class StreamResponse(
        val episodes: List<StreamEpisodeItem> = emptyList(),
    )

    @Serializable
    data class StreamEpisodeItem(
        val episode: Int = 1,
        val season: Int = 1,
        val hosters: List<HosterItem> = emptyList(),
    )

    @Serializable
    data class HosterItem(
        val hoster: String? = null,
        val language: String? = null,
        val redirect_uri: String? = null,
    )

    @Serializable
    data class EpisodeData(
        val slug: String? = null,
        val anilistId: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val globalEpisode: Int? = null,
        val hasSub: Boolean = true,
        val hasDub: Boolean = true,
        val subProviders: List<String> = emptyList(),
        val dubProviders: List<String> = emptyList(),
    )

    @Serializable
    data class ThirdPartyM3u8Response(
        @SerialName("stream_data") val streamData: ThirdPartyStreamData? = null,
    )

    @Serializable
    data class ThirdPartyStreamData(
        @SerialName("m3u8_url") val m3u8Url: String? = null,
        @SerialName("has_dub") val hasDub: Boolean = false,
        @SerialName("thumbnails_vtt_url") val thumbnailsVttUrl: String? = null,
        val subtitles: List<ThirdPartySubtitleItem> = emptyList(),
    )

    @Serializable
    data class ThirdPartySubtitleItem(
        val url: String? = null,
        val title: String? = null,
        @SerialName("language_name") val languageName: String? = null,
        val language: String? = null,
    )

    @Serializable
    data class ThirdPartyResponse(
        val data: List<ThirdPartyItem> = emptyList(),
    )

    @Serializable
    data class ThirdPartyItem(
        val server: String? = null,
        val audio: String? = null,
        val player_url: String? = null,
    )

    @Serializable
    data class FlixcloudChapterDto(
        val start: Long? = null,
        val end: Long? = null,
    )

    @Serializable
    data class FlixcloudSubtitleDto(
        val url: String? = null,
        val language: String? = null,
    )

    @Serializable
    data class FlixcloudEmbedDataDto(
        val subtitles: List<FlixcloudSubtitleDto>? = null,
        @SerialName("thumbnails_vtt") val thumbnailsVtt: String? = null,
        @SerialName("intro_chapter") val introChapter: FlixcloudChapterDto? = null,
        @SerialName("outro_chapter") val outroChapter: FlixcloudChapterDto? = null,
    )

    @Serializable
    data class DecFlixCloudTokenResponseDto(
        val status: Int? = null,
        val result: DecFlixCloudTokenResultDto? = null,
    )

    @Serializable
    data class DecFlixCloudTokenResultDto(
        val token: String = "",
        val context: JsonObject = JsonObject(emptyMap()),
    )

    @Serializable
    data class DecFlixCloudStreamResponseDto(
        val status: Int? = null,
        val result: DecFlixCloudStreamResultDto? = null,
    )

    @Serializable
    data class DecFlixCloudStreamResultDto(
        val stream: String = "",
        val context: JsonObject = JsonObject(emptyMap()),
    )
}
