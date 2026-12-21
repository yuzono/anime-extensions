package eu.kanade.tachiyomi.animeextension.en.vidbox

import android.net.Uri
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidsrcextractor.VidsrcExtractor
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Vidbox :
    AniSource(),
    ConfigurableAnimeSource {

    private val tmdbApiKey = "ef311eb0b9b07b9c73e9fb0a732cc150"
    private val apiBaseUrl = "https://api.themoviedb.org/3"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)
        .add("Accept", "application/json, text/plain, */*")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val vidsrcExtractor by lazy { VidsrcExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val vidrockHeaders: Headers by lazy {
        super.headersBuilder()
            .set("Referer", "https://vidrock.ru/")
            .set("Origin", "https://vidrock.ru")
            .build()
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val request = GET("$apiBaseUrl/trending/all/day?api_key=$tmdbApiKey&page=$page", headers)
        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val request = GET("$apiBaseUrl/discover/movie?api_key=$tmdbApiKey&page=$page&sort_by=primary_release_date.desc&vote_count.gte=10", headers)
        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val request = if (query.isNotBlank()) {
            GET("$apiBaseUrl/search/multi?api_key=$tmdbApiKey&query=${Uri.encode(query)}&page=$page", headers)
        } else {
            var mediaType = "trending"
            var sortBy = "popularity.desc"
            val genreIds = mutableListOf<String>()

            for (filter in filters) {
                when (filter) {
                    is Filters.MediaTypeFilter -> mediaType = filter.selected

                    is Filters.SortFilter -> sortBy = filter.selected

                    is Filters.GenreFilter -> {
                        filter.state.forEach { check ->
                            if (check.state) genreIds.add(check.value)
                        }
                    }

                    else -> {}
                }
            }

            val endpoint = when (mediaType) {
                "movie" -> {
                    val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
                    "$apiBaseUrl/discover/movie?api_key=$tmdbApiKey&page=$page&sort_by=$sortBy$genreParam"
                }

                "tv" -> {
                    val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
                    "$apiBaseUrl/discover/tv?api_key=$tmdbApiKey&page=$page&sort_by=$sortBy$genreParam"
                }

                else -> {
                    "$apiBaseUrl/trending/all/day?api_key=$tmdbApiKey&page=$page"
                }
            }
            GET(endpoint, headers)
        }

        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val isMovie = anime.url.contains("movie")
        val id = anime.url.substringAfterLast("/").substringBefore("?")

        if (isMovie) {
            val updatedAnime = if (fetchDetails) {
                try {
                    val response = client.newCall(GET("$apiBaseUrl/movie/$id?api_key=$tmdbApiKey", headers)).execute()
                    response.parseAs<MovieDetailsDto>(json).toSAnime(anime.url)
                } catch (_: Exception) {
                    anime
                }
            } else {
                anime
            }
            val updatedEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        name = "Full Movie"
                        episode_number = 1.0f
                        url = if (anime.url.startsWith("/")) anime.url else "/movie/$id"
                    },
                )
            } else {
                episodes
            }
            return SAnimeUpdate(updatedAnime, updatedEpisodes)
        }

        val tvDetails = try {
            client.newCall(GET("$apiBaseUrl/tv/$id?api_key=$tmdbApiKey", headers)).execute().parseAs<TvDetailsDto>(json)
        } catch (_: Exception) {
            null
        }

        val updatedAnime = if (fetchDetails) {
            tvDetails?.toSAnime(anime.url) ?: anime
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            parseTvEpisodes(id, tvDetails)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun parseTvEpisodes(id: String, tvDetails: TvDetailsDto?): List<SEpisode> {
        val episodeList = try {
            val seasons = tvDetails?.seasons ?: emptyList()
            val validSeasons = seasons.filter {
                val sNum = it.season_number ?: 0
                sNum > 0 && (it.episode_count ?: 0) > 0
            }.ifEmpty {
                seasons.filter { (it.episode_count ?: 0) > 0 }
            }

            coroutineScope {
                validSeasons.map { season ->
                    async(Dispatchers.IO) {
                        val seasonNum = season.season_number ?: 1
                        val count = season.episode_count ?: 1
                        val loaded = try {
                            val seasonRes = client.newCall(GET("$apiBaseUrl/tv/$id/season/$seasonNum?api_key=$tmdbApiKey", headers)).execute()
                            val seasonDetails = seasonRes.parseAs<SeasonDetailsDto>(json)
                            val eps = seasonDetails.episodes ?: emptyList()
                            eps.map { it.toSEpisode(id.toLong(), seasonNum) }
                        } catch (_: Exception) {
                            emptyList()
                        }

                        if (loaded.isNotEmpty()) {
                            loaded
                        } else if (count > 0) {
                            (1..count).map { epNum ->
                                SEpisode.create().apply {
                                    name = "S$seasonNum E$epNum - Episode $epNum"
                                    episode_number = epNum.toFloat()
                                    url = "/tv/$id?season=$seasonNum&episode=$epNum"
                                    scanlator = "Season $seasonNum"
                                }
                            }
                        } else {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
        } catch (_: Exception) {
            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie / Episode 1"
                    episode_number = 1.0f
                    url = "/movie/$id"
                },
            )
        }

        if (episodeList.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    name = "Episode 1"
                    episode_number = 1.0f
                    url = "/tv/$id?season=1&episode=1"
                },
            )
        }

        return episodeList.distinctBy { it.url }.reversed()
    }

    // ============================ Dynamic Hoster Discovery =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val isMovie = episode.url.contains("movie")
        val id = if (isMovie) {
            episode.url.substringAfterLast("/").substringBefore("?")
        } else {
            episode.url.substringAfter("/tv/").substringBefore("?")
        }

        val parsedUri = Uri.parse("https://dummy.com${episode.url}")
        val season = parsedUri.getQueryParameter("season") ?: "1"
        val ep = parsedUri.getQueryParameter("episode") ?: "1"

        val path = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"
        val hosters = mutableListOf<Hoster>()

        // 1. Premier All-in-One Multi-Quality Folder
        hosters.add(Hoster(hosterName = "⭐ All Servers (Auto / Multi-Quality)", hosterUrl = "vidrock:ALL:$path"))

        // 2. Query active dynamic servers
        try {
            val apiRes = client.newCall(GET("https://vidrock.ru/api/$path", vidrockHeaders)).execute()
            val serverMap = apiRes.parseAs<Map<String, VidrockServerDto?>>(json)

            serverMap.forEach { (serverName, dto) ->
                if (dto != null && !dto.url.isNullOrBlank()) {
                    val lang = dto.language ?: ""
                    val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
                    val label = when (serverName) {
                        "Atlas" -> "Server 1 (Atlas - 1080p HLS)"
                        "Orion" -> "Server 2 (Orion - 1080p HLS)"
                        "Lyra" -> "Server 3 (Lyra - 1080p HLS)"
                        "Astra" -> "Server 4 (Astra - Direct MP4)"
                        "Vega" -> "Server 5 (Vega - Fast HLS)"
                        "Nova" -> "Server 6 (Nova)"
                        "Luna" -> "Server 7 (Luna)"
                        else -> "Server ($serverName$langSuffix)"
                    }
                    hosters.add(Hoster(hosterName = label, hosterUrl = "vidrock:$serverName:$path"))
                }
            }
        } catch (_: Exception) {}

        // Fallback default servers if API call failed
        if (hosters.size == 1) {
            hosters.add(Hoster(hosterName = "Server 1 (Atlas - 1080p HLS)", hosterUrl = "vidrock:Atlas:$path"))
            hosters.add(Hoster(hosterName = "Server 2 (Orion - 1080p HLS)", hosterUrl = "vidrock:Orion:$path"))
            hosters.add(Hoster(hosterName = "Server 3 (Lyra - 1080p HLS)", hosterUrl = "vidrock:Lyra:$path"))
            hosters.add(Hoster(hosterName = "Server 4 (Astra - Direct MP4)", hosterUrl = "vidrock:Astra:$path"))
            hosters.add(Hoster(hosterName = "Server 5 (Vega - Fast HLS)", hosterUrl = "vidrock:Vega:$path"))
        }

        // 3. Alternative External Video Hosters
        hosters.add(Hoster(hosterName = "Server (VidSrc)", hosterUrl = "vidsrc:$path"))
        hosters.add(Hoster(hosterName = "Server (Vidfast)", hosterUrl = "vidfast:$path"))
        hosters.add(Hoster(hosterName = "Server (MoviesAPI)", hosterUrl = "moviesapi:$path"))
        hosters.add(Hoster(hosterName = "Server (2Embed)", hosterUrl = "2embed:$path"))
        hosters.add(Hoster(hosterName = "Server (Flicky)", hosterUrl = "flicky:$path"))
        hosters.add(Hoster(hosterName = "Server (Nxsha)", hosterUrl = "nxsha:$path"))

        return orderHostersByPref(hosters)
    }

    private fun orderHostersByPref(hosters: List<Hoster>): List<Hoster> {
        val prefServer = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
        return hosters.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    // ============================ Stream Extraction =============================
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawUrl = hoster.hosterUrl
        val subTracks = mutableListOf<Track>()

        val path = rawUrl.substringAfter(":")
        val isMovie = path.startsWith("movie") || rawUrl.endsWith(":movie")
        val id = when {
            path.startsWith("movie/") -> path.substringAfter("movie/").substringBefore("?")
            path.startsWith("tv/") -> path.substringAfter("tv/").substringBefore("/")
            rawUrl.contains(":") -> rawUrl.split(":").getOrNull(1) ?: ""
            else -> ""
        }

        val season = if (!isMovie && path.startsWith("tv/")) {
            path.split("/").getOrNull(2) ?: "1"
        } else if (!isMovie && rawUrl.contains(":")) {
            rawUrl.split(":").getOrNull(2) ?: "1"
        } else {
            "1"
        }

        val ep = if (!isMovie && path.startsWith("tv/")) {
            path.split("/").getOrNull(3) ?: "1"
        } else if (!isMovie && rawUrl.contains(":")) {
            rawUrl.split(":").getOrNull(3) ?: "1"
        } else {
            "1"
        }

        val subPath = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"

        // 1. Multi-Language Subtitles Extraction
        if (id.isNotBlank()) {
            val subHeaders = super.headersBuilder()
                .set("Referer", "https://vidrock.ru/")
                .build()

            try {
                val subReq = GET("https://sub.vdrk.site/v2/$subPath", subHeaders)
                val subRes = client.newCall(subReq).execute()
                val subList = subRes.parseAs<List<SubtitleDto>>(json)
                subList.forEach { sub ->
                    val subUrl = sub.file ?: sub.url
                    val subLabel = sub.display ?: sub.label ?: sub.language ?: "Subtitle"
                    if (!subUrl.isNullOrBlank()) {
                        subTracks.add(Track(subUrl, subLabel))
                    }
                }
            } catch (_: Exception) {}

            try {
                val subReq = GET("https://sub.wyzie.ru/v2/$subPath", subHeaders)
                val subRes = client.newCall(subReq).execute()
                val subList = subRes.parseAs<List<SubtitleDto>>(json)
                subList.forEach { sub ->
                    val subUrl = sub.url ?: sub.file
                    val subLabel = sub.display ?: sub.label ?: sub.language ?: "Subtitle"
                    if (!subUrl.isNullOrBlank()) {
                        subTracks.add(Track(subUrl, subLabel))
                    }
                }
            } catch (_: Exception) {}
        }

        val videoList = mutableListOf<Video>()

        when {
            // Vidrock ALL Servers Concurrent Extraction
            rawUrl.startsWith("vidrock:ALL:") -> {
                val vPath = rawUrl.removePrefix("vidrock:ALL:")
                videoList.addAll(extractAllVidrock(vPath, subTracks))
            }

            // Specific Vidrock Server Extraction
            rawUrl.startsWith("vidrock:") -> {
                val parts = rawUrl.removePrefix("vidrock:").split(":", limit = 2)
                val targetServer = parts.getOrNull(0) ?: "Atlas"
                val vPath = parts.getOrNull(1) ?: ""
                val res = extractSingleVidrock(targetServer, vPath, subTracks)
                if (res.isNotEmpty()) {
                    videoList.addAll(res)
                } else {
                    // Fallback to all working servers if selected one was empty/down
                    videoList.addAll(extractAllVidrock(vPath, subTracks))
                }
            }

            // VidSrc Extractor
            rawUrl.startsWith("vidsrc:") -> {
                val vidsrcPath = rawUrl.removePrefix("vidsrc:")
                val embedUrl = "https://vidsrc.to/embed/$vidsrcPath"
                try {
                    videoList.addAll(vidsrcExtractor.videosFromUrl(embedUrl, hosterName = "VidSrc", subtitleList = subTracks))
                } catch (_: Exception) {}
            }

            // Vidfast Provider
            rawUrl.startsWith("vidfast:") -> {
                val vPath = rawUrl.removePrefix("vidfast:")
                val embedUrl = "https://vidfast.vc/$vPath"
                videoList.addAll(extractUniversalWithFallback(embedUrl, "Vidfast", subTracks))
            }

            // MoviesAPI Provider
            rawUrl.startsWith("moviesapi:") -> {
                val vPath = rawUrl.removePrefix("moviesapi:")
                val embedUrl = "https://moviesapi.to/$vPath"
                videoList.addAll(extractUniversalWithFallback(embedUrl, "MoviesAPI", subTracks))
            }

            // 2Embed Provider
            rawUrl.startsWith("2embed:") -> {
                val vPath = rawUrl.removePrefix("2embed:")
                val embedUrl = "https://www.2embed.stream/embed/$vPath"
                videoList.addAll(extractUniversalWithFallback(embedUrl, "2Embed", subTracks))
            }

            // Flicky Provider
            rawUrl.startsWith("flicky:") -> {
                val vPath = rawUrl.removePrefix("flicky:")
                val embedUrl = if (vPath.startsWith("movie")) {
                    "https://flicky.host/embed/movie/?id=$id"
                } else {
                    "https://flicky.host/embed/tv/?id=$id&season=$season&episode=$ep"
                }
                videoList.addAll(extractUniversalWithFallback(embedUrl, "Flicky", subTracks))
            }

            // Nxsha Provider
            rawUrl.startsWith("nxsha:") -> {
                val vPath = rawUrl.removePrefix("nxsha:")
                val embedUrl = "https://nxsha.space/embed/$vPath"
                videoList.addAll(extractUniversalWithFallback(embedUrl, "Nxsha", subTracks))
            }
        }

        // Clean & Attach Global Subtitle Tracks
        val distinctSubs = subTracks.distinctBy { it.url }
        val cleanedList = videoList.map { v ->
            val cleanTitle = v.videoTitle
                .replace(Regex("^(vidfast|vidlink|vidsrc|2embed|smashy|multiembed|vidrock)\\s*-\\s*", RegexOption.IGNORE_CASE), "")
                .trim()
                .ifBlank { "Auto" }

            Video(
                videoUrl = v.videoUrl,
                videoTitle = cleanTitle,
                headers = v.headers,
                audioTracks = v.audioTracks,
                subtitleTracks = (v.subtitleTracks.orEmpty() + distinctSubs).distinctBy { it.url },
            )
        }

        return cleanedList.sortVideos()
    }

    private suspend fun extractAllVidrock(vPath: String, subTracks: List<Track>): List<Video> = coroutineScope {
        val serverMap: Map<String, VidrockServerDto?> = try {
            val apiRes = client.newCall(GET("https://vidrock.ru/api/$vPath", vidrockHeaders)).execute()
            apiRes.parseAs<Map<String, VidrockServerDto?>>(json)
        } catch (_: Exception) {
            emptyMap()
        }

        serverMap.entries.mapNotNull { (serverName, serverDto) ->
            if (serverDto == null || serverDto.url.isNullOrBlank()) return@mapNotNull null
            async {
                try {
                    val streamUrl = decryptVidrock(serverDto.url)
                    if (streamUrl.isBlank()) return@async emptyList<Video>()

                    val lang = serverDto.language ?: ""
                    val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
                    val prefix = "$serverName$langSuffix - "

                    if (serverName.equals("Astra", ignoreCase = true)) {
                        val astraRes = client.newCall(GET(streamUrl, vidrockHeaders)).execute()
                        val astraItems = astraRes.parseAs<List<AstraItemDto>>(json)
                        astraItems.mapNotNull { item ->
                            if (!item.url.isNullOrBlank()) {
                                val res = item.resolution ?: 720
                                Video(
                                    videoUrl = item.url,
                                    videoTitle = "$prefix${res}p (MP4)",
                                    headers = vidrockHeaders,
                                    subtitleTracks = subTracks,
                                )
                            } else {
                                null
                            }
                        }
                    } else if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                        playlistUtils.extractFromHls(
                            playlistUrl = streamUrl,
                            referer = "https://vidrock.ru/",
                            masterHeaders = vidrockHeaders,
                            videoHeaders = vidrockHeaders,
                            videoNameGen = { q -> "$prefix$q" },
                            subtitleList = subTracks,
                        )
                    } else {
                        listOf(
                            Video(
                                videoUrl = streamUrl,
                                videoTitle = "$prefix Direct Stream",
                                headers = vidrockHeaders,
                                subtitleTracks = subTracks,
                            ),
                        )
                    }
                } catch (_: Exception) {
                    emptyList<Video>()
                }
            }
        }.awaitAll().flatten()
    }

    private fun extractSingleVidrock(serverName: String, vPath: String, subTracks: List<Track>): List<Video> {
        return try {
            val apiRes = client.newCall(GET("https://vidrock.ru/api/$vPath", vidrockHeaders)).execute()
            val serverMap = apiRes.parseAs<Map<String, VidrockServerDto?>>(json)
            val serverDto = serverMap[serverName] ?: return emptyList()

            if (serverDto.url.isNullOrBlank()) return emptyList()
            val streamUrl = decryptVidrock(serverDto.url)
            if (streamUrl.isBlank()) return emptyList()

            val lang = serverDto.language ?: ""
            val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
            val prefix = "$serverName$langSuffix - "

            if (serverName.equals("Astra", ignoreCase = true)) {
                val astraRes = client.newCall(GET(streamUrl, vidrockHeaders)).execute()
                val astraItems = astraRes.parseAs<List<AstraItemDto>>(json)
                astraItems.mapNotNull { item ->
                    if (!item.url.isNullOrBlank()) {
                        val res = item.resolution ?: 720
                        Video(
                            videoUrl = item.url,
                            videoTitle = "$prefix${res}p (MP4)",
                            headers = vidrockHeaders,
                            subtitleTracks = subTracks,
                        )
                    } else {
                        null
                    }
                }
            } else if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "https://vidrock.ru/",
                    masterHeaders = vidrockHeaders,
                    videoHeaders = vidrockHeaders,
                    videoNameGen = { q -> "$prefix$q" },
                    subtitleList = subTracks,
                )
            } else {
                listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "$prefix Direct Stream",
                        headers = vidrockHeaders,
                        subtitleTracks = subTracks,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractUniversalWithFallback(embedUrl: String, hosterLabel: String, subTracks: List<Track>): List<Video> {
        val embedHeaders = super.headersBuilder()
            .set("Referer", embedUrl)
            .build()

        return try {
            val videos = universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = "$hosterLabel - ")
            videos.map { v ->
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = embedHeaders,
                    audioTracks = v.audioTracks,
                    subtitleTracks = (v.subtitleTracks.orEmpty() + subTracks).distinctBy { it.url },
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decryptVidrock(b64url: String): String {
        return runCatching {
            val decoded = Base64.decode(b64url, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (decoded.size < 28) return@runCatching ""
            val iv = decoded.copyOfRange(0, 12)
            val ciphertextAndTag = decoded.copyOfRange(12, decoded.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(VIDROCK_AES_KEY, "AES")
            val gcmSpec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            val plaintext = cipher.doFinal(ciphertextAndTag)
            String(plaintext, Charsets.UTF_8)
        }.getOrDefault("")
    }

    // ============================== Settings / Preferences ===============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Preferred Server",
            summary = "%s",
            entries = listOf(
                "⭐ All Servers (Auto / Multi-Quality)",
                "Atlas (1080p HLS)",
                "Orion (1080p HLS)",
                "Lyra (1080p HLS)",
                "Astra (Direct MP4)",
                "Vega (Fast HLS)",
                "VidSrc",
                "Vidfast",
                "MoviesAPI",
                "2Embed",
                "Flicky",
                "Nxsha",
            ),
            entryValues = listOf(
                "All Servers",
                "Atlas",
                "Orion",
                "Lyra",
                "Astra",
                "Vega",
                "VidSrc",
                "Vidfast",
                "MoviesAPI",
                "2Embed",
                "Flicky",
                "Nxsha",
            ),
            default = PREF_HOSTER_DEFAULT,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p", "Auto"),
            entryValues = listOf("1080", "720", "480", "360", "Auto"),
            default = PREF_QUALITY_DEFAULT,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val qualityPref = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(qualityPref, ignoreCase = true) }
                .thenByDescending { getVideoQualityWeight(it.videoTitle) },
        )
    }

    private fun getVideoQualityWeight(title: String): Int {
        val lower = title.lowercase()
        return when {
            lower.contains("4k") || lower.contains("2160p") -> 4000
            lower.contains("1080p") -> 1080
            lower.contains("720p") -> 720
            lower.contains("480p") -> 480
            lower.contains("360p") -> 360
            lower.contains("hevc") || lower.contains("x265") -> 50
            lower.contains("av1") -> 60
            lower.contains("10-bit") || lower.contains("hdr") -> 10
            else -> 0
        }
    }

    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "All Servers"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val VIDROCK_AES_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
