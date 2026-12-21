package eu.kanade.tachiyomi.animeextension.en.moviewala

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Response
import org.jsoup.nodes.Document

@Source
abstract class Moviewala :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val noCacheClient by lazy {
        client.newBuilder()
            .cache(null)
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(noCacheClient, headers) }

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        noCacheClient.newCall(GET("$baseUrl/en/categories/action", headers)).execute().use { parseListPage(it, page) }
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        noCacheClient.newCall(GET("$baseUrl/en/movies-2026", headers)).execute().use { parseListPage(it, page) }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val categoryFilter = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val category = categoryFilter?.selected

        val url = if (!query.isNullOrBlank()) {
            "$baseUrl/en/categories/action"
        } else if (!category.isNullOrBlank() && category != "all") {
            "$baseUrl/en/categories/$category"
        } else {
            "$baseUrl/en/categories/action"
        }

        val doc = noCacheClient.newCall(GET(url, headers)).execute().use { it.asJsoup() }

        val allAnimes = parseAnimeListFromJsonLd(doc)
        val filtered = if (!query.isNullOrBlank()) {
            allAnimes.filter { it.title.contains(query, ignoreCase = true) }
        } else {
            allAnimes
        }

        val pageSize = 20
        val start = (page - 1) * pageSize
        val end = minOf(start + pageSize, filtered.size)
        val hasNext = end < filtered.size

        AnimesPage(if (start < filtered.size) filtered.subList(start, end) else emptyList(), hasNext)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
    )

    // ======================== Parse Helpers ================================

    private fun parseAnimeListFromJsonLd(doc: Document): List<SAnime> {
        val jsonLdScript = doc.select("script[type=application/ld+json]")
            .map { it.data() }
            .firstOrNull { it.contains("\"ItemList\"") } ?: return emptyList()

        val urlPattern = Regex(""""url"\s*:\s*"(https://moviewala\.tv/en/(movies|series)/[^"]+)"""")
        val namePattern = Regex(""""name"\s*:\s*"([^"]+)"""")

        val urls = urlPattern.findAll(jsonLdScript).map { it.groupValues[1] }.toList()
        val names = namePattern.findAll(jsonLdScript).drop(1).map { it.groupValues[1] }.toList()

        return urls.mapIndexed { index, url ->
            SAnime.create().apply {
                title = names.getOrElse(index) { url.substringAfterLast("/") }
                setUrlWithoutDomain(url.removePrefix(baseUrl))
                thumbnail_url = ""
            }
        }
    }

    private fun parseListPage(response: Response, page: Int): AnimesPage {
        val doc = response.asJsoup()
        val cards = doc.select("a.group\\/card[href*='/en/movies/'], a.group\\/card[href*='/en/series/']")
        val animes = if (cards.isNotEmpty()) {
            cards.map { el ->
                SAnime.create().apply {
                    setUrlWithoutDomain(el.attr("href"))
                    title = el.selectFirst("h3")?.text() ?: el.attr("href").substringAfterLast("/")
                    thumbnail_url = el.selectFirst("img")?.attr("abs:src") ?: ""
                }
            }
        } else {
            parseAnimeListFromJsonLd(doc)
        }

        return AnimesPage(animes, false)
    }

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val doc = noCacheClient.newCall(GET("$baseUrl${anime.url}", headers)).execute().use { it.asJsoup() }

        val updatedAnime = if (fetchDetails) {
            val movieJsonLd = doc.select("script[type=application/ld+json]")
                .map { it.data() }
                .firstOrNull { it.contains("\"Movie\"") || it.contains("\"TVSeries\"") }

            SAnime.create().apply {
                url = anime.url
                if (movieJsonLd != null) {
                    val nameMatch = Regex(""""name"\s*:\s*"([^"]+)"""").find(movieJsonLd)
                    val descMatch = Regex(""""description"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(movieJsonLd)
                    val ratingMatch = Regex(""""ratingValue"\s*:\s*"([^"]+)"""").find(movieJsonLd)
                    val genreMatches = Regex(""""genre"\s*:\s*\[([^\]]+)\]""").find(movieJsonLd)
                        ?.groupValues?.get(1)
                        ?.let { Regex(""""([^"]+)"""").findAll(it).map { m -> m.groupValues[1] }.toList() }
                    val directorMatch = Regex(""""director"\s*:\s*\{[^}]*"name"\s*:\s*"([^"]+)"""").find(movieJsonLd)
                    val trailerMatch = Regex(""""embedUrl"\s*:\s*"https://www\.youtube\.com/embed/([^"]+)"""").find(movieJsonLd)
                    val imageMatch = Regex(""""image"\s*:\s*"([^"]+)"""").find(movieJsonLd)

                    title = nameMatch?.groupValues?.get(1) ?: anime.title
                    thumbnail_url = imageMatch?.groupValues?.get(1) ?: anime.thumbnail_url
                    genre = genreMatches?.joinToString(", ")
                    author = directorMatch?.groupValues?.get(1)

                    val synopsis = descMatch?.groupValues?.get(1)
                        ?.replace("\\n", "\n")
                        ?.replace("\\\"", "\"") ?: ""
                    val score = ratingMatch?.groupValues?.get(1)
                    val trailerId = trailerMatch?.groupValues?.get(1)

                    description = buildString {
                        if (score != null) {
                            val s = score.toDoubleOrNull()
                            if (s != null && s > 0) {
                                val full = (s / 2).toInt().coerceIn(0, 5)
                                append("${"★".repeat(full)}${"☆".repeat(5 - full)} ${"%.1f".format(s)}/10")
                                append("\n\n")
                            }
                        }
                        if (synopsis.isNotBlank()) append(synopsis)
                        if (!trailerId.isNullOrBlank()) {
                            append("\n\n[Trailer](https://www.youtube.com/watch?v=$trailerId)")
                        }
                    }.trim()

                    status = SAnime.COMPLETED
                } else {
                    val h1 = doc.selectFirst("h1")?.text() ?: anime.title
                    title = h1.substringBefore("(").trim()
                    thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content") ?: anime.thumbnail_url
                    description = doc.select("section p.text-\\[15px\\]").text()
                    genre = doc.select("a[href*='/en/categories/']").joinToString(", ") { it.text() }
                }
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val tmdbId = extractTmdbId(doc) ?: throw Exception("TMDB ID not found")

            if (anime.url.contains("/series/")) {
                val timestamp = System.currentTimeMillis() / 1000
                val playerUrl = "https://player.silverlinehub.org/?tmdb_id=$tmdbId&type=series&_=$timestamp"
                val playerHtml = noCacheClient.newCall(GET(playerUrl, headers)).execute().use { it.body.string() }

                val seasonsRegex = Regex("""seasons\\*":\s*(\[.*?\])\s*,\s*\\*"series\\*"""")
                val seasonsJsonEscaped = seasonsRegex.find(playerHtml)?.groupValues?.get(1)
                    ?: throw Exception("Seasons data not found in player page")

                val cleanJson = seasonsJsonEscaped
                    .replace("\\\"", "\"")
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")

                val seasons = cleanJson.parseAs<List<PlayerSeasonDto>>()
                val episodesList = mutableListOf<SEpisode>()

                for (season in seasons) {
                    val seasonNum = season.season_number ?: continue
                    for (episode in season.episodes ?: emptyList()) {
                        val episodeNum = episode.episode_number ?: continue
                        episodesList.add(
                            SEpisode.create().apply {
                                url = "${anime.url}?tmdb_id=$tmdbId&season=$seasonNum&episode=$episodeNum"
                                name = "S$seasonNum E$episodeNum ${episode.title ?: ""}".trim()
                                episode_number = episodeNum.toFloat()
                            },
                        )
                    }
                }

                episodesList.reversed()
            } else {
                listOf(
                    SEpisode.create().apply {
                        url = "${anime.url}?tmdb_id=$tmdbId"
                        name = "Movie"
                        episode_number = 1.0f
                    },
                )
            }
        } else {
            episodes
        }

        SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================ Video Links =============================

    private fun extractTmdbId(doc: Document): String? {
        val html = doc.html()

        val tmdbIdRegex = Regex("""tmdbId\\*"\s*:\s*(\d+)""")
        val tmdbId = tmdbIdRegex.find(html)?.groupValues?.get(1)
        if (!tmdbId.isNullOrBlank()) return tmdbId

        val playerUrlRegex = Regex("""playerUrl\\*":\\*"(https?://[^\\"]+)""")
        val playerUrl = playerUrlRegex.find(html)?.groupValues?.get(1)
        if (!playerUrl.isNullOrBlank()) {
            val decodedUrl = playerUrl.replace("\\u0026", "&").replace("\\u002f", "/")
            val idFromUrl = Regex("""tmdb_id=(\d+)""").find(decodedUrl)?.groupValues?.get(1)
            if (!idFromUrl.isNullOrBlank()) return idFromUrl
        }

        val ogImage = doc.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val tmdbFromOg = Regex("""image\.tmdb\.org/t/p/\w+/([^.]+)""").find(ogImage)?.groupValues?.get(1)
        if (!tmdbFromOg.isNullOrBlank()) return tmdbFromOg

        return null
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Silverline", hosterUrl = "$baseUrl${episode.url}"),
    )

    private fun fetchPlayerHtml(playerUrl: String): String {
        val request = GET(playerUrl, headers).newBuilder()
            .header("Cache-Control", "no-cache, no-store, must-revalidate")
            .header("Pragma", "no-cache")
            .build()
        return noCacheClient.newCall(request).execute().use { it.body.string() }
    }

    private fun extractVideoUrl(html: String, season: String?, episode: String?): String = if (season != null && episode != null) {
        val seasonsRegex = Regex("""seasons\\*":\s*(\[.*?\])\s*,\s*\\*"series\\*"""")
        val seasonsJsonEscaped = seasonsRegex.find(html)?.groupValues?.get(1)
            ?: throw Exception("Seasons data not found in player page")

        val cleanJson = seasonsJsonEscaped
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\u0026", "&")

        val seasons = cleanJson.parseAs<List<PlayerSeasonDto>>()
        val matchingEpisode = seasons.firstOrNull { it.season_number == season.toIntOrNull() }
            ?.episodes?.firstOrNull { it.episode_number == episode.toIntOrNull() }
            ?: throw Exception("Episode S${season}E$episode not found in player page")

        matchingEpisode.playback?.hls ?: throw Exception("HLS stream URL not found for episode")
    } else {
        val hlsRegex = Regex("""hls\\*":\\*"([^"]+)""")
        val rawHls = hlsRegex.find(html)?.groupValues?.get(1)
            ?: throw Exception("HLS stream URL not found in player page")
        rawHls.split("\\\"")[0]
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("\\u002f", "/")
            .removeSuffix("\\")
    }

    private fun isUrlExpired(url: String): Boolean {
        val expStr = Regex("""[?&]e=(\d+)""").find(url)?.groupValues?.get(1) ?: return false
        val exp = expStr.toLongOrNull() ?: return false
        val now = System.currentTimeMillis() / 1000
        return exp <= (now + 30)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val uri = android.net.Uri.parse(hoster.hosterUrl)
        val tmdbId = uri.getQueryParameter("tmdb_id") ?: throw Exception("TMDB ID not found")
        val season = uri.getQueryParameter("season")
        val episode = uri.getQueryParameter("episode")

        fun getPlayerUrl(): String {
            val timestamp = System.currentTimeMillis() / 1000
            return if (season != null && episode != null) {
                "https://player.silverlinehub.org/?tmdb_id=$tmdbId&type=series&_=$timestamp"
            } else {
                "https://player.silverlinehub.org/?tmdb_id=$tmdbId&_=$timestamp"
            }
        }

        var playerUrl = getPlayerUrl()
        var html = fetchPlayerHtml(playerUrl)
        var videoUrl = extractVideoUrl(html, season, episode)

        // Silverline uses Next.js ISR/CDN caching. If a video has not been accessed recently,
        // the first response serves stale cached HTML with an expired token (HTTP 410 Gone),
        // which triggers a background cache revalidation on their server.
        // If the token is expired, refetch immediately to get the newly generated valid token.
        if (isUrlExpired(videoUrl)) {
            playerUrl = getPlayerUrl()
            html = fetchPlayerHtml(playerUrl)
            videoUrl = extractVideoUrl(html, season, episode)
        }

        try {
            playlistUtils.extractFromHls(
                playlistUrl = videoUrl,
                referer = playerUrl,
                masterHeaders = headers,
                videoHeaders = headers,
            )
        } catch (e: Exception) {
            val playerUrlRetry = getPlayerUrl()
            val retryHtml = fetchPlayerHtml(playerUrlRetry)
            val retryVideoUrl = extractVideoUrl(retryHtml, season, episode)
            playlistUtils.extractFromHls(
                playlistUrl = retryVideoUrl,
                referer = playerUrlRetry,
                masterHeaders = headers,
                videoHeaders = headers,
            )
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString("pref_quality", "1080") ?: "1080"
        return sortedByDescending { it.videoTitle.contains(prefQuality, ignoreCase = true) }
            .sortedByDescending { it.resolution }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = "pref_quality"
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"
            screen.addPreference(this)
        }
    }
}

@Serializable
data class PlayerSeasonDto(
    val episodes: List<PlayerEpisodeDto>? = emptyList(),
    val season_number: Int? = null,
)

@Serializable
data class PlayerEpisodeDto(
    val episode_number: Int? = null,
    val playback: PlayerPlaybackDto? = null,
    val title: String? = null,
)

@Serializable
data class PlayerPlaybackDto(
    val hls: String? = null,
)
