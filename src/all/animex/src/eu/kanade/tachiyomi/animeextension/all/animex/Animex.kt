package eu.kanade.tachiyomi.animeextension.all.animex

import android.net.Uri
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.BaseAnmxResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.HostResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.KotoHostResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.LoliResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.NeroResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.SoraResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.VidcloudHostResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.YukiResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.ZenResolver
import eu.kanade.tachiyomi.animeextension.all.animex.hosts.ZunaResolver
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

@Source
abstract class Animex :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val json: Json by lazy {
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addNetworkInterceptor(AnimexInterceptor(network.client.cookieJar))

    private val proxy: AnimexProxy by lazy { AnimexProxy(client, json) }

    private val resolvers: Map<String, HostResolver> = listOf(
        NeroResolver,
        YukiResolver,
        ZunaResolver,
        LoliResolver,
        SoraResolver,
        ZenResolver,
        VidcloudHostResolver,
        KotoHostResolver,
    ).associateBy { it.id.lowercase() }

    override fun headersBuilder() = super.headersBuilder().apply {
        set("User-Agent", ANIMEX_API_UA)
        set("Referer", "https://animex.one/")
        set("Origin", "https://animex.one")
        set("Accept", "application/json, text/plain, */*")
    }

    private fun getPreferredServer(): String {
        val server = preferences.getString("pref_preferred_server", "nero") ?: "nero"
        return if (server == "auto") "nero" else server.lowercase()
    }

    private fun getPreferredQuality(): String = preferences.getString("pref_preferred_quality", "1080") ?: "1080"

    private fun getPreferredType(): String = preferences.getString("pref_preferred_type", "sub") ?: "sub"

    // ============================== POPULAR / LATEST ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildPopularAnimeRequest(page)).execute().use(::parseCatalogResponse)
    }

    private fun buildPopularAnimeRequest(page: Int): Request {
        val queryBody = GraphQLRequest(
            query = """
                query CatalogAnime(${'$'}filter: AnimeCatalogFilterInput, ${'$'}sort: [AnimeSortInput!], ${'$'}limit: Int, ${'$'}offset: Int) {
                  catalogAnime(filter: ${'$'}filter, sort: ${'$'}sort, limit: ${'$'}limit, offset: ${'$'}offset) {
                    items {
                      id
                      anilistId
                      titleRomaji
                      titleEnglish
                      coverImage
                      bannerImage
                      backdropUrl
                      description
                      status
                      format
                      averageScore
                      popularity
                      episodeCount
                      seasonYear
                      season
                      color
                      genres
                    }
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(
                sort = listOf(AnimeSortInput("POPULARITY", "DESC")),
                limit = 30,
                offset = (page - 1) * 30,
            ),
        )
        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST("https://graphql.animex.one/graphql", headers, body)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildLatestUpdatesRequest(page)).execute().use(::parseCatalogResponse)
    }

    private fun buildLatestUpdatesRequest(page: Int): Request {
        val queryBody = GraphQLRequest(
            query = """
                query CatalogAnime(${'$'}filter: AnimeCatalogFilterInput, ${'$'}sort: [AnimeSortInput!], ${'$'}limit: Int, ${'$'}offset: Int) {
                  catalogAnime(filter: ${'$'}filter, sort: ${'$'}sort, limit: ${'$'}limit, offset: ${'$'}offset) {
                    items {
                      id
                      anilistId
                      titleRomaji
                      titleEnglish
                      coverImage
                      bannerImage
                      backdropUrl
                      description
                      status
                      format
                      averageScore
                      popularity
                      episodeCount
                      seasonYear
                      season
                      color
                      genres
                    }
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(
                sort = listOf(AnimeSortInput("CREATED_AT", "DESC")),
                limit = 30,
                offset = (page - 1) * 30,
            ),
        )
        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST("https://graphql.animex.one/graphql", headers, body)
    }

    // ============================== SEARCH / DISCOVERY ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchAnimeRequest(page, query, filters)).execute().use(::parseCatalogResponse)
    }

    private fun buildSearchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        var selectedSort = listOf(AnimeSortInput("POPULARITY", "DESC"))
        var selectedGenres: List<String>? = null
        var selectedFormats: List<String>? = null
        var selectedStatus: List<String>? = null
        var selectedSeason: List<String>? = null
        var selectedYear: Int? = null

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> {
                    val sortVal = filter.toValue()
                    selectedSort = listOf(
                        when (sortVal) {
                            "TRENDING_DESC" -> AnimeSortInput("TRENDING", "DESC")
                            "POPULARITY_DESC" -> AnimeSortInput("POPULARITY", "DESC")
                            "SCORE_DESC" -> AnimeSortInput("AVERAGE_SCORE", "DESC")
                            "FAVOURITES_DESC" -> AnimeSortInput("FAVOURITES", "DESC")
                            "START_DATE_DESC" -> AnimeSortInput("CREATED_AT", "DESC")
                            "START_DATE" -> AnimeSortInput("CREATED_AT", "ASC")
                            else -> AnimeSortInput("POPULARITY", "DESC")
                        },
                    )
                }

                is StatusFilter -> {
                    val value = filter.toValue()
                    if (value.isNotEmpty()) selectedStatus = listOf(value)
                }

                is SeasonFilter -> {
                    val value = filter.toValue()
                    if (value.isNotEmpty()) selectedSeason = listOf(value)
                }

                is FormatFilter -> {
                    val formats = filter.state.filter { it.state }.map { it.value }
                    if (formats.isNotEmpty()) selectedFormats = formats
                }

                is GenreFilter -> {
                    val genres = filter.state.filter { it.state }.map { it.value }
                    if (genres.isNotEmpty()) selectedGenres = genres
                }

                is YearFilter -> {
                    val value = filter.state
                    if (value.isNotBlank()) selectedYear = value.toIntOrNull()
                }

                else -> {}
            }
        }

        val filterInput = AnimeCatalogFilterInput(
            query = if (query.isNotBlank()) query else null,
            statusIn = selectedStatus,
            seasonIn = selectedSeason,
            seasonYearMin = selectedYear,
            seasonYearMax = selectedYear,
            formatIn = selectedFormats,
            genres = selectedGenres,
        )

        val queryBody = GraphQLRequest(
            query = """
                query CatalogAnime(${'$'}filter: AnimeCatalogFilterInput, ${'$'}sort: [AnimeSortInput!], ${'$'}limit: Int, ${'$'}offset: Int) {
                  catalogAnime(filter: ${'$'}filter, sort: ${'$'}sort, limit: ${'$'}limit, offset: ${'$'}offset) {
                    items {
                      id
                      anilistId
                      titleRomaji
                      titleEnglish
                      coverImage
                      bannerImage
                      backdropUrl
                      description
                      status
                      format
                      averageScore
                      popularity
                      episodeCount
                      seasonYear
                      season
                      color
                      genres
                    }
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(
                filter = filterInput,
                sort = selectedSort,
                limit = 30,
                offset = (page - 1) * 30,
            ),
        )

        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST("https://graphql.animex.one/graphql", headers, body)
    }

    private fun parseCatalogResponse(response: Response): AnimesPage {
        val responseBody = response.body.string()
        val result = json.decodeFromString<CatalogAnimeResponse>(responseBody)
        val animeList = result.data?.catalogAnime?.items?.map { item ->
            SAnime.create().apply {
                val titleSlug = item.id.substringBeforeLast("-")
                url = "/anime/$titleSlug-${item.anilistId}?id=${item.id}"
                title = item.titleEnglish ?: item.titleRomaji ?: "Unknown Title"
                thumbnail_url = item.coverImage?.extraLarge
                description = item.description
                genre = item.genres.joinToString()
            }
        } ?: emptyList()
        return AnimesPage(animeList, animeList.size >= 30)
    }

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

        val detailsDeferred = if (fetchDetails) {
            async {
                val anilistId = anime.url.substringAfter("/anime/").substringBefore("?").trimEnd('/').substringAfterLast("-").toIntOrNull()
                    ?: anime.url.split("/").getOrNull(2)?.toIntOrNull()
                    ?: throw Exception("Invalid anime URL: ${anime.url}")

                val queryBody = GraphQLRequest(
                    query = """
                        query GetAnime(${'$'}anilistId: Int) {
                          anime(anilistId: ${'$'}anilistId) {
                            id
                            anilistId
                            malId
                            titleRomaji
                            titleEnglish
                            description
                            coverImage
                            bannerImage
                            status
                            format
                            genres
                            averageScore
                            seasonYear
                            season
                          }
                        }
                    """.trimIndent(),
                    variables = GraphQLVariables(anilistId = anilistId),
                )
                val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = POST("https://graphql.animex.one/graphql", headers, body)
                client.newCall(request).execute().use { parseAnimeDetailsResponse(it) }
            }
        } else {
            null
        }

        val episodesDeferred = if (fetchEpisodes) {
            async {
                val resolvedSlug = extractSlug(anime.url)
                    ?: resolveSlugFromAnilistId(anime.url)
                    ?: throw Exception("Could not resolve slug for URL: ${anime.url}")

                val episodesRequest = GET("https://pp.animex.one/rest/api/episodes?id=$resolvedSlug", headers)
                client.newCall(episodesRequest).execute().use { episodeListParseWithSlug(it, resolvedSlug, anime) }
            }
        } else {
            null
        }

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    private fun parseAnimeDetailsResponse(response: Response): SAnime {
        val responseBody = response.body.string()
        val result = json.decodeFromString<GetAnimeResponse>(responseBody)
        val anime = result.data?.anime ?: throw Exception("Anime not found")

        return SAnime.create().apply {
            title = anime.titleEnglish ?: anime.titleRomaji ?: "Unknown Title"
            thumbnail_url = anime.coverImage?.extraLarge
            description = buildString {
                anime.description?.let { append(it) }
                anime.averageScore?.let { append("\n\nScore: $it/100") }
                anime.seasonYear?.let { append("\nYear: $it") }
                anime.season?.let { append("\nSeason: $it") }
            }
            genre = anime.genres.joinToString()
            status = when (anime.status?.uppercase()) {
                "FINISHED" -> SAnime.COMPLETED
                "RELEASING" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            initialized = true
        }
    }

    // ============================== RELATED ANIME ==============================

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = false

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val anilistId = anime.url.substringAfter("/anime/").substringBefore("?").trimEnd('/').substringAfterLast("-").toIntOrNull()
            ?: anime.url.split("/").getOrNull(2)?.toIntOrNull()
            ?: throw Exception("Invalid anime URL: ${anime.url}")

        val queryBody = GraphQLRequest(
            query = """
                query GetAnimeRelations(${'$'}anilistId: Int) {
                  anime(anilistId: ${'$'}anilistId) {
                    relations {
                      animeId
                      anilistId
                      title
                      titleEnglish
                      titleRomaji
                      relationType
                      coverImage
                      image
                    }
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(anilistId = anilistId),
        )
        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = POST("https://graphql.animex.one/graphql", headers, body)
        val result = client.newCall(request).execute().use { response ->
            json.decodeFromString<GetAnimeRelationsResponse>(response.body.string())
        }
        val relations = result.data?.anime?.relations ?: return@withContext emptyList()
        relations
            .filter { !it.animeId.isNullOrBlank() && it.anilistId > 0 }
            .distinctBy { it.anilistId }
            .groupBy { it.relationType?.takeIf { t -> t.isNotBlank() } ?: "Related" }
            .map { (type, rels) ->
                val animes = rels.map { rel ->
                    val id = rel.animeId!!
                    val titleSlug = id.substringBeforeLast("-")
                    SAnime.create().apply {
                        url = "/anime/$titleSlug-${rel.anilistId}?id=$id"
                        title = rel.titleEnglish ?: rel.titleRomaji ?: rel.title ?: "Unknown Title"
                        thumbnail_url = rel.coverImage?.extraLarge ?: rel.image
                    }
                }
                Related(type, animes)
            }
    }

    // ============================== EPISODE HELPERS ==============================

    private fun extractSlug(url: String): String? = when {
        url.contains("?id=") -> url.substringAfter("?id=").substringBefore("&")
        url.contains("&id=") -> url.substringAfter("&id=").substringBefore("&")
        else -> null
    }

    private fun resolveSlugFromAnilistId(url: String): String? {
        val anilistId = url.substringAfter("/anime/").substringBefore("?").substringAfterLast("-").toIntOrNull()
            ?: url.split("/").getOrNull(2)?.toIntOrNull() ?: return null

        val queryBody = GraphQLRequest(
            query = """
                query GetAnime(${'$'}anilistId: Int) {
                  anime(anilistId: ${'$'}anilistId) {
                    id
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(anilistId = anilistId),
        )
        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = POST("https://graphql.animex.one/graphql", headers, body)
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val result = json.decodeFromString<GetAnimeResponse>(response.body.string())
                    result.data?.anime?.id
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun episodeListParseWithSlug(response: Response, slug: String, anime: SAnime? = null): List<SEpisode> {
        if (!response.isSuccessful) {
            response.close()
            return emptyList()
        }
        val restEpisodes = json.decodeFromString<List<RestEpisode>>(response.body.string())

        val animePath = anime?.url?.substringAfter("/anime/")?.substringBefore("?")
        val titleSlug = animePath?.substringBeforeLast("-") ?: slug.substringBeforeLast("-")
        val anilistId = animePath?.substringAfterLast("-") ?: ""

        return restEpisodes.map { episode ->
            val num = episode.number ?: 0f
            SEpisode.create().apply {
                val numStr = if (num % 1f == 0f) num.toInt().toString() else num.toString()
                name = "Episode $numStr${episode.titles?.en?.let { ": $it" } ?: ""}"
                episode_number = num
                preview_url = episode.img?.takeIf { it.isNotBlank() }
                summary = episode.description?.takeIf { it.isNotBlank() }
                fillermark = episode.isFiller == true
                url = if (anilistId.isNotEmpty()) {
                    "/watch/$titleSlug-$anilistId-episode-$numStr?id=$slug"
                } else {
                    "/watch/$slug/$numStr"
                }
            }
        }.sortedByDescending { it.episode_number }
    }

    // ============================== 2-TIER HOSTER LIST ==============================

    private class ServerHolder(
        val id: String,
        val name: String,
        var subStyle: String = "",
        var hasSub: Boolean = false,
        var hasDub: Boolean = false,
    )

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val url = episode.url
        val slug = extractSlug(url)
            ?: url.split("/").getOrNull(2)
            ?: throw Exception("Invalid episode URL: $url")
        val epNum = if (url.contains("-episode-")) {
            url.substringAfter("-episode-").substringBefore("?")
        } else {
            url.substringBefore("?").split("/").getOrNull(3) ?: "1"
        }

        val disabledServers = preferences.getStringSet("pref_disabled_servers", emptySet()) ?: emptySet()
        val preferredServer = getPreferredServer()
        val preferredType = getPreferredType()

        val serverMap = linkedMapOf<String, ServerHolder>()

        try {
            val serversRequest = GET("https://pp.animex.one/rest/api/servers?id=$slug&epNum=$epNum", headers)
            client.newCall(serversRequest).execute().use { response ->
                if (response.isSuccessful) {
                    val serversData = json.decodeFromString<ServersResponse>(response.body.string())

                    for (provider in serversData.subProviders) {
                        val pid = provider.id?.lowercase() ?: continue
                        if (pid in disabledServers) continue
                        val subStyle = when {
                            provider.tip?.contains("soft sub", ignoreCase = true) == true -> " [Soft Subs]"
                            provider.tip?.contains("hard sub", ignoreCase = true) == true -> " [Hard Subs]"
                            else -> ""
                        }
                        val name = (provider.id ?: pid).uppercase()
                        val holder = serverMap.getOrPut(pid) { ServerHolder(pid, name) }
                        holder.hasSub = true
                        if (subStyle.isNotEmpty()) holder.subStyle = subStyle
                    }

                    for (provider in serversData.dubProviders) {
                        val pid = provider.id?.lowercase() ?: continue
                        if (pid in disabledServers) continue
                        val name = (provider.id ?: pid).uppercase()
                        val holder = serverMap.getOrPut(pid) { ServerHolder(pid, name) }
                        holder.hasDub = true
                    }
                }
            }
        } catch (_: Exception) {}

        // Add external web hosters if not disabled
        if ("zen" !in disabledServers) {
            val holder = serverMap.getOrPut("zen") { ServerHolder("zen", "ZEN") }
            holder.hasSub = true
        }
        if ("vidcloud" !in disabledServers) {
            val holder = serverMap.getOrPut("vidcloud") { ServerHolder("vidcloud", "ZORO (VIDCLOUD)") }
            holder.hasSub = true
            holder.hasDub = true
        }
        if ("koto" !in disabledServers) {
            val holder = serverMap.getOrPut("koto") { ServerHolder("koto", "KOTO") }
            holder.hasSub = true
            holder.hasDub = true
        }

        // Fallback default hosters if upstream servers API failed completely
        if (serverMap.isEmpty()) {
            listOf("nero", "yuki", "zuna").forEach { pid ->
                val holder = serverMap.getOrPut(pid) { ServerHolder(pid, pid.uppercase()) }
                holder.hasSub = true
                if (pid in listOf("nero", "yuki")) holder.hasDub = true
            }
        }

        // Create exactly 1 Hoster per unique server with combined Sub & Dub capabilities
        val hosterList = serverMap.values.map { server ->
            val typesList = mutableListOf<String>()
            if (server.hasSub) typesList.add("sub")
            if (server.hasDub) typesList.add("dub")
            val typesParam = typesList.joinToString(",")

            val audioBadge = when {
                server.hasSub && server.hasDub -> " [Sub, Dub]"
                server.hasDub -> " [Dub]"
                else -> " [Sub]"
            }
            val displayName = "${server.name}$audioBadge${server.subStyle}"

            Hoster(
                hosterName = displayName,
                hosterUrl = "$url&providerId=${server.id}&types=$typesParam&subStyle=${Uri.encode(server.subStyle)}",
            )
        }

        // 2-Tier Hoster priority sorting: preferred server first, then server offering preferred audio type
        hosterList.sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains(preferredServer, ignoreCase = true) }
                .thenByDescending {
                    when (preferredType) {
                        "dub" -> it.hosterName.contains("Dub", ignoreCase = true)
                        else -> it.hosterName.contains("Sub", ignoreCase = true)
                    }
                },
        )
    }

    // ============================== VIDEO LIST (DISPATCH TO RESOLVERS) ==============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val uri = Uri.parse("https://animex.one$url")

        val slug = uri.getQueryParameter("id")
            ?: extractSlug(url)
            ?: url.split("/").getOrNull(2)
            ?: throw Exception("Invalid episode URL: $url")

        val epNum = if (url.contains("-episode-")) {
            url.substringAfter("-episode-").substringBefore("?")
        } else {
            url.substringBefore("?").split("/").getOrNull(3) ?: "1"
        }

        val providerId = uri.getQueryParameter("providerId")?.lowercase() ?: "nero"
        val typesParam = uri.getQueryParameter("types") ?: uri.getQueryParameter("type") ?: "sub"
        val types = typesParam.split(",").filter { it.isNotBlank() }

        val subStyle = uri.getQueryParameter("subStyle")
            ?: when {
                hoster.hosterName.contains("[Soft Subs]", ignoreCase = true) -> " [Soft Subs]"
                hoster.hosterName.contains("[Hard Subs]", ignoreCase = true) -> " [Hard Subs]"
                else -> ""
            }

        val resolver = resolvers[providerId] ?: object : BaseAnmxResolver() {
            override val id = providerId
            override val displayName = providerId.uppercase()
        }
        val watchPath = uri.encodedPath ?: ""

        // Concurrently fetch Sub and Dub streams together
        val videoDeferreds = types.map { type ->
            async {
                try {
                    resolver.getVideos(
                        slug = slug,
                        epNum = epNum,
                        type = type,
                        subStyle = subStyle,
                        client = client,
                        baseHeaders = headers,
                        proxy = proxy,
                        json = json,
                        watchPath = watchPath,
                    )
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }

        val allVideos = videoDeferreds.awaitAll().flatten()

        val preferredType = getPreferredType()
        val preferredQuality = getPreferredQuality()

        // Sort videos: preferred audio type first, then preferred resolution
        allVideos.sortedWith(
            compareByDescending<Video> {
                when (preferredType) {
                    "dub" -> it.videoTitle.contains("(DUB)", ignoreCase = true) || it.videoTitle.contains("dub", ignoreCase = true)
                    else -> it.videoTitle.contains("(SUB)", ignoreCase = true) || it.videoTitle.contains("sub", ignoreCase = true)
                }
            }.thenByDescending {
                it.videoTitle.contains(preferredQuality, ignoreCase = true)
            },
        )
    }

    // ============================== SEEK PREVIEWS ==============================

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return null
        val vttUrl = internal.removePrefix(THUMBNAILS_PREFIX).toHttpUrlOrNull() ?: return null
        val vttHeaders = (video.headers ?: headers).newBuilder()
            .removeAll("Origin")
            .set("Accept", "*/*")
            .build()
        return client.get(vttUrl, vttHeaders).use { VideoThumbnails.fromVtt(it) }
    }

    // ============================== FILTERS & PREFERENCES ==============================

    override fun getFilterList() = getAnimexFilterList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = "pref_preferred_server"
            title = "Preferred Server"
            entries = arrayOf("Nero", "Yuki", "Zuna", "Loli", "Zen", "Zoro (Vidcloud)", "Koto", "Sora")
            entryValues = arrayOf("nero", "yuki", "zuna", "loli", "zen", "vidcloud", "koto", "sora")
            setDefaultValue("nero")
            summary = "%s"
        }.also { screen.addPreference(it) }

        ListPreference(screen.context).apply {
            key = "pref_preferred_type"
            title = "Preferred Audio/Sub Type"
            entries = arrayOf("Subtitled (SUB)", "Dubbed (DUB)")
            entryValues = arrayOf("sub", "dub")
            setDefaultValue("sub")
            summary = "%s"
        }.also { screen.addPreference(it) }

        ListPreference(screen.context).apply {
            key = "pref_preferred_quality"
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"
        }.also { screen.addPreference(it) }

        MultiSelectListPreference(screen.context).apply {
            key = "pref_disabled_servers"
            title = "Disable Servers"
            entries = arrayOf("Nero", "Yuki", "Zuna", "Loli", "Zen", "Zoro (Vidcloud)", "Koto", "Sora")
            entryValues = arrayOf("nero", "yuki", "zuna", "loli", "zen", "vidcloud", "koto", "sora")
            setDefaultValue(emptySet<String>())
        }.also { screen.addPreference(it) }
    }

    companion object {
        const val THUMBNAILS_PREFIX = "thumbnails:"
    }
}
