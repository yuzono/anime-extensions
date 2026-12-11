package eu.kanade.tachiyomi.animeextension.en.cinemacity

import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import extensions.utils.Source
import extensions.utils.asJsoup
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response

class CinemaCity : Source() {

    override val name = "CinemaCity"

    override val baseUrl = "https://cinemacity.cc"

    override val lang = "en"

    override val supportsLatest = true

    private val defaultUserAgentString by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull() ?: CloudflareInterceptor.DEFAULT_USER_AGENT
    }

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val cookies = runCatching {
                    CookieManager.getInstance().getCookie(request.url.toString())
                }.getOrNull()

                val builder = request.newBuilder()
                if (!cookies.isNullOrEmpty()) {
                    builder.header("Cookie", cookies)
                }
                chain.proceed(builder.build())
            }
            .addInterceptor(CloudflareInterceptor(network.client))
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder {
        val customUa = preferences.getString(PREF_USER_AGENT_KEY, "")?.trim()

        return super.headersBuilder()
            .apply {
                if (!customUa.isNullOrBlank()) {
                    set("User-Agent", customUa)
                }
            }
            .add("Referer", "$baseUrl/")
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val pageUrl = if (page > 1) "$baseUrl/f/sort=news_read/order=desc/page/$page/" else "$baseUrl/f/sort=news_read/order=desc/"
        val response = client.newCall(GET(pageUrl, headers)).execute()
        return parseAnimeListPage(response, page)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val pageUrl = if (page > 1) "$baseUrl/f/sort=date/order=desc/page/$page/" else "$baseUrl/f/sort=date/order=desc/"
        val response = client.newCall(GET(pageUrl, headers)).execute()
        return parseAnimeListPage(response, page)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val formBody = FormBody.Builder()
                .add("do", "search")
                .add("subaction", "search")
                .add("story", query)
                .build()

            val request = POST("$baseUrl/index.php?do=search", headers, formBody)
            val response = client.newCall(request).execute()
            return parseAnimeListPage(response, page)
        }

        val typeFilter = filters.filterIsInstance<TypeFilter>().firstOrNull()?.selected ?: "movies"
        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()?.selected
        val qualityFilter = filters.filterIsInstance<QualityFilter>().firstOrNull()?.selected
        val statusFilter = filters.filterIsInstance<StatusFilter>().firstOrNull()?.selected
        val yearFilter = filters.filterIsInstance<YearFilter>().firstOrNull()?.state?.trim() ?: ""

        val genreGroup = filters.filterIsInstance<GenreGroup>().firstOrNull()
        val selectedGenres = genreGroup?.state?.filter { it.state }?.map { it.slug }?.joinToString(",") ?: ""

        val targetUrl = when {
            selectedGenres.isNotBlank() || yearFilter.isNotBlank() || !sortFilter.isNullOrBlank() || !qualityFilter.isNullOrBlank() || !statusFilter.isNullOrBlank() -> {
                val catId = if (typeFilter == "tv-series") "2" else "1"
                buildString {
                    append("$baseUrl/f/cat=$catId/")
                    if (selectedGenres.isNotBlank()) append("genre=$selectedGenres/")
                    if (yearFilter.isNotBlank()) append("year=$yearFilter/")
                    if (!sortFilter.isNullOrBlank()) append("$sortFilter/")
                    if (!qualityFilter.isNullOrBlank()) append("quality=$qualityFilter/")
                    if (!statusFilter.isNullOrBlank()) append("status=$statusFilter/")
                    if (page > 1) append("page/$page/")
                }
            }

            else -> {
                if (page > 1) "$baseUrl/$typeFilter/page/$page/" else "$baseUrl/$typeFilter/"
            }
        }

        val response = client.newCall(GET(targetUrl, headers)).execute()
        return parseAnimeListPage(response, page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
        YearFilter(),
        QualityFilter(),
        StatusFilter(),
        GenreGroup(),
    )

    private fun parseAnimeListPage(response: Response, page: Int = 1): AnimesPage {
        val doc = response.asJsoup()
        val animes = mutableListOf<SAnime>()

        val mainContent = doc.selectFirst("#dle-content, .dle-content") ?: doc

        val containers = mainContent.select("div[class*=\"dar-short_item\"], div[class*=\"short-story\"], div[class*=\"_item\"]")
        val targetElements = if (containers.isNotEmpty()) containers else mainContent.select("a[href*=\"/movies/\"], a[href*=\"/tv-series/\"]")

        for (element in targetElements) {
            val linkEl = if (element.tagName() == "a") element else element.selectFirst("a[href*=\"/movies/\"], a[href*=\"/tv-series/\"]") ?: continue
            val href = linkEl.attr("href")
            if (!href.endsWith(".html") || href.contains("#watch")) continue

            val itemTitle = linkEl.text().ifBlank { element.selectFirst("img")?.attr("alt") ?: "" }
            if (itemTitle.isBlank()) continue

            val imgEl = element.selectFirst("img") ?: element.parent()?.selectFirst("img")

            animes.add(
                SAnime.create().apply {
                    title = itemTitle
                    setUrlWithoutDomain(href)
                    thumbnail_url = imgEl?.absUrl("src")
                    fetch_type = FetchType.Episodes
                },
            )
        }

        val distinctAnimes = animes.distinctBy { it.url }

        val nextPageNum = page + 1
        val hasNext = doc.select(".navigation a, .pagination a, a[href*=\"/page/\"]").any { link ->
            val href = link.attr("href")
            href.contains("/page/$nextPageNum/") || link.text().trim() == ">" || link.text().contains("Next", ignoreCase = true)
        }

        return AnimesPage(distinctAnimes, hasNext)
    }

    // =========================== Anime Details ============================
    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = client.newCall(GET("$baseUrl${anime.url}", headers)).execute().asJsoup()

        val descriptionText = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst(".dle-comm_text, .ta-full_desc, .synopsis")?.text() ?: ""
        val genres = doc.select("a[href*=\"/genre/\"]").map { it.text() }.distinct().joinToString(", ")

        return SAnime.create().apply {
            title = anime.title
            thumbnail_url = anime.thumbnail_url
            genre = genres.ifBlank { null }
            description = descriptionText.trim()
            fetch_type = FetchType.Episodes
            initialized = true
        }
    }

    // ============================== Episodes ==============================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val response = client.newCall(GET("$baseUrl${anime.url}", headers)).execute()
        val html = response.body.string()

        val episodes = mutableListOf<SEpisode>()

        val atobMatches = ATOB_REGEX.findAll(html)
        for (match in atobMatches) {
            val b64 = match.groupValues[1]
            val decoded = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue

            if ("file:" !in decoded) continue

            val fileContent = extractFileJson(decoded)
            if (fileContent.isBlank()) continue

            if (fileContent.startsWith("[")) {
                // TV Series or Movie playlist JSON
                runCatching {
                    val jsonArray = json.parseToJsonElement(fileContent).jsonArray
                    var globalEpNum = 1.0f
                    for (itemObj in jsonArray) {
                        val itemTitle = itemObj.jsonObject["title"]?.jsonPrimitive?.content ?: ""
                        val folder = itemObj.jsonObject["folder"]?.jsonArray
                        val directFile = itemObj.jsonObject["file"]?.jsonPrimitive?.content

                        if (folder != null) {
                            // TV Series (Seasons & Episodes)
                            var epIndexInSeason = 1
                            for (epObj in folder) {
                                val epTitle = epObj.jsonObject["title"]?.jsonPrimitive?.content ?: "Episode $epIndexInSeason"
                                val stableUrl = "${anime.url}#${itemTitle.trim()}-$epIndexInSeason"
                                epIndexInSeason++

                                episodes.add(
                                    SEpisode.create().apply {
                                        name = "$itemTitle $epTitle".trim()
                                        url = stableUrl
                                        episode_number = globalEpNum++
                                    },
                                )
                            }
                        } else if (!directFile.isNullOrBlank()) {
                            // Movie in JSON
                            episodes.add(
                                SEpisode.create().apply {
                                    name = if (itemTitle.isNotBlank()) itemTitle else anime.title
                                    url = "${anime.url}#movie"
                                    episode_number = 1.0f
                                },
                            )
                        }
                    }
                }
            } else if (fileContent.contains(".m3u8")) {
                // Single Movie stream
                episodes.add(
                    SEpisode.create().apply {
                        name = anime.title
                        url = "${anime.url}#movie"
                        episode_number = 1.0f
                    },
                )
            }
        }

        if (episodes.isEmpty()) {
            val directM3u8 = M3U8_REGEX.find(html)?.groupValues?.get(1)
            if (!directM3u8.isNullOrBlank()) {
                episodes.add(
                    SEpisode.create().apply {
                        name = anime.title
                        url = "${anime.url}#movie"
                        episode_number = 1.0f
                    },
                )
            }
        }

        if (episodes.isEmpty()) {
            throw Exception("No episodes available for this title on CinemaCity")
        }

        return episodes.reversed()
    }

    private fun extractFileJson(decoded: String): String {
        val idx = decoded.indexOf("file:")
        if (idx == -1) return ""
        val rest = decoded.substring(idx + 5).trimStart()
        if (rest.isEmpty()) return ""

        val quoteChar = rest[0]
        if (quoteChar == '\'' || quoteChar == '"') {
            val content = rest.substring(1)
            val endMarker1 = "$quoteChar, poster:"
            val endMarker2 = "$quoteChar, default_quality:"
            val endMarker3 = "$quoteChar, preload:"

            var endIdx = content.indexOf(endMarker1)
            if (endIdx == -1) endIdx = content.indexOf(endMarker2)
            if (endIdx == -1) endIdx = content.indexOf(endMarker3)

            if (endIdx != -1) {
                return content.substring(0, endIdx)
            }
        }
        return ""
    }

    // ============================ Video Links =============================
    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val epUrl = episode.url
        if (epUrl.isBlank()) return emptyList()

        val pageUrl = if (epUrl.contains("#")) epUrl.substringBefore("#") else epUrl
        val hash = if (epUrl.contains("#")) epUrl.substringAfter("#") else ""

        val (streamUrl, subtitles) = if (hash.isNotBlank() && (pageUrl.endsWith(".html") || pageUrl.startsWith("/"))) {
            val response = client.newCall(GET("$baseUrl$pageUrl", headers)).execute()
            val html = response.body.string()
            findStreamAndSubsFromHtml(html, hash)
        } else {
            Pair(epUrl, emptyList())
        }

        if (streamUrl.isBlank()) return emptyList()

        return playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            referer = "$baseUrl/",
            masterHeaders = headers,
            videoHeaders = headers,
            videoNameGen = { quality -> "CinemaCity - $quality" },
            subtitleList = subtitles,
        )
    }

    private fun findStreamAndSubsFromHtml(html: String, hash: String): Pair<String, List<Track>> {
        val atobMatches = ATOB_REGEX.findAll(html)
        for (match in atobMatches) {
            val b64 = match.groupValues[1]
            val decoded = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue

            if ("file:" !in decoded) continue

            val fileContent = extractFileJson(decoded)
            if (fileContent.isBlank()) continue

            if (fileContent.startsWith("[")) {
                runCatching {
                    val jsonArray = json.parseToJsonElement(fileContent).jsonArray
                    for (itemObj in jsonArray) {
                        val itemTitle = itemObj.jsonObject["title"]?.jsonPrimitive?.content ?: ""
                        val folder = itemObj.jsonObject["folder"]?.jsonArray
                        val directFile = itemObj.jsonObject["file"]?.jsonPrimitive?.content
                        val topSubtitle = itemObj.jsonObject["subtitle"]?.jsonPrimitive?.content ?: ""

                        if (folder != null) {
                            var epIndexInSeason = 1
                            for (epObj in folder) {
                                val targetHash = "${itemTitle.trim()}-$epIndexInSeason"
                                val file = epObj.jsonObject["file"]?.jsonPrimitive?.content
                                val epSubtitle = epObj.jsonObject["subtitle"]?.jsonPrimitive?.content ?: topSubtitle
                                epIndexInSeason++

                                if (targetHash.equals(hash, ignoreCase = true) || targetHash.replace(" ", "").equals(hash.replace(" ", ""), ignoreCase = true)) {
                                    if (!file.isNullOrBlank()) {
                                        val tracks = parseSubtitleTracks(epSubtitle)
                                        return Pair(file, tracks)
                                    }
                                }
                            }
                        } else if (!directFile.isNullOrBlank()) {
                            if (hash == "movie" || hash.isNotBlank()) {
                                val tracks = parseSubtitleTracks(topSubtitle)
                                return Pair(directFile, tracks)
                            }
                        }
                    }
                }
            } else if (fileContent.contains(".m3u8")) {
                val topSubtitle = SUBTITLE_REGEX.find(decoded)?.groupValues?.get(1) ?: ""
                val tracks = parseSubtitleTracks(topSubtitle)
                return Pair(fileContent, tracks)
            }
        }

        return Pair(M3U8_REGEX.find(html)?.groupValues?.get(1) ?: "", emptyList())
    }

    private fun parseSubtitleTracks(subtitleStr: String): List<Track> {
        if (subtitleStr.isBlank()) return emptyList()
        val unescaped = unescapeUnicode(subtitleStr)
        val tracks = mutableListOf<Track>()
        unescaped.split(",").forEach { entry ->
            val trimmed = entry.trim()
            if (trimmed.isNotBlank()) {
                val label = trimmed.substringBefore("]").removePrefix("[").trim()
                val url = trimmed.substringAfter("]").trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    tracks.add(Track(url, label.ifBlank { "Subtitle" }))
                } else if (url.startsWith("//")) {
                    tracks.add(Track("https:$url", label.ifBlank { "Subtitle" }))
                } else if (url.startsWith("/")) {
                    tracks.add(Track("$baseUrl$url", label.ifBlank { "Subtitle" }))
                }
            }
        }
        return tracks
    }

    private fun unescapeUnicode(str: String): String {
        val regex = Regex("""\\u([0-9a-fA-F]{4})""")
        return regex.replace(str) { match ->
            val codePoint = match.groupValues[1].toInt(16)
            codePoint.toChar().toString()
        }.replace("\\/", "/")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution },
        )
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "360p"),
            entryValues = listOf("1080p", "720p", "360p"),
        )
        screen.addEditTextPreference(
            key = PREF_USER_AGENT_KEY,
            title = "User-Agent Header",
            summary = "Custom User-Agent header for Cloudflare (Leave blank for System Default)",
            default = "",
        )
    }

    companion object {
        private val ATOB_REGEX = Regex("""eval\(atob\("([^"]+)"\)\)""")
        private val M3U8_REGEX = Regex("""["']?(https?://[^"'\s]+\.m3u8[^"'\s]*)["']?""")
        private val SUBTITLE_REGEX = Regex("""["']?subtitle["']?\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_USER_AGENT_KEY = "pref_user_agent"
    }
}
