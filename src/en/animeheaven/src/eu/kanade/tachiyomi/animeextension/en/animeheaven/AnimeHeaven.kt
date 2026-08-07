package eu.kanade.tachiyomi.animeextension.en.animeheaven

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.utils.Source
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element
import java.net.URI

class AnimeHeaven : Source() {

    override val name = "AnimeHeaven"

    override val baseUrl = "https://animeheaven.me"

    override val lang = "en"

    override val supportsLatest = true

    private val noCookieClient by lazy {
        client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val response = client.newCall(GET("$baseUrl/popular.php", headers)).execute()
        return parseAnimeListPage(response)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val response = client.newCall(GET("$baseUrl/new.php", headers)).execute()
        return parseAnimeListPage(response)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isNotBlank()) {
            if (page > 1) return AnimesPage(emptyList(), false)
            val response = client.newCall(GET("$baseUrl/search.php?s=${trimmedQuery.encodeForQuery()}", headers)).execute()
            return parseSearchAnimeListPage(response)
        }

        val genreFilter = filters.filterIsInstance<GenreFilter>().firstOrNull()
        val selectedGenre = genreFilter?.getSelectedValue() ?: ""

        if (selectedGenre.isNotBlank()) {
            if (page > 1) return AnimesPage(emptyList(), false)
            val response = client.newCall(GET("$baseUrl/tags.php?tag=${selectedGenre.encodeForQuery()}", headers)).execute()
            return parseSearchAnimeListPage(response)
        }

        return getPopularAnime(page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters below"),
        GenreFilter(),
    )

    private fun parseAnimeListPage(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animeList = doc.select("div.chart.bc1").mapNotNull { element ->
            parseChartElement(element)
        }
        return AnimesPage(animeList, false)
    }

    private fun parseSearchAnimeListPage(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animeList = doc.select("div.similarimg").mapNotNull { element ->
            parseSimilarElement(element)
        }
        return AnimesPage(animeList, false)
    }

    private fun parseChartElement(element: Element): SAnime? {
        val linkEl = element.selectFirst("a[href^=anime.php]") ?: return null
        val href = linkEl.attr("href")
        if (href.isBlank()) return null

        val imgEl = element.selectFirst("img.coverimg")
        val titleText = element.selectFirst("div.charttitle a")?.text()
            ?: imgEl?.attr("alt")
            ?: linkEl.text()
        if (titleText.isBlank()) return null

        val path = if (href.startsWith("/")) href else "/$href"

        return SAnime.create().apply {
            title = titleText.replace("&#039;", "'").trim()
            setUrlWithoutDomain(path)
            thumbnail_url = imgEl?.absUrl("src")
            fetch_type = FetchType.Episodes
        }
    }

    private fun parseSimilarElement(element: Element): SAnime? {
        val linkEl = element.selectFirst("a[href^=anime.php]") ?: return null
        val href = linkEl.attr("href")
        if (href.isBlank()) return null

        val imgEl = element.selectFirst("img")
        val titleText = element.selectFirst("div.similarname a")?.text()
            ?: imgEl?.attr("alt")
            ?: linkEl.text()
        if (titleText.isBlank()) return null

        val path = if (href.startsWith("/")) href else "/$href"

        return SAnime.create().apply {
            title = titleText.replace("&#039;", "'").trim()
            setUrlWithoutDomain(path)
            thumbnail_url = imgEl?.absUrl("src")
            fetch_type = FetchType.Episodes
        }
    }

    // =========================== Anime Details ============================
    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val path = if (anime.url.startsWith("/")) anime.url else "/${anime.url}"
        val response = client.newCall(GET("$baseUrl$path", headers)).execute()
        val doc = response.asJsoup()
        val infoDiv = doc.selectFirst("div.infodiv")

        val titleText = infoDiv?.selectFirst("div.infotitle")?.text()
            ?: anime.title

        val synopsis = infoDiv?.selectFirst("div.infodes")?.text()?.replace("&#039;", "'") ?: ""
        val posterUrl = doc.selectFirst("img.posterimg")?.absUrl("src") ?: anime.thumbnail_url

        val tags = infoDiv?.select("div.infotags a, div.infotags div.boxitem")
            ?.map { it.text().trim() }
            ?.filter { it.isNotBlank() }
            ?.joinToString(", ")

        val yearInfo = infoDiv?.selectFirst("div.infoyear")?.text() ?: ""
        val scoreMatch = Regex("""Score:\s*(\d+(?:\.\d+)?(?:/10)?)""", RegexOption.IGNORE_CASE).find(yearInfo)
        val scoreVal = scoreMatch?.groupValues?.get(1)?.substringBefore("/10")?.toDoubleOrNull()

        return SAnime.create().apply {
            title = titleText.replace("&#039;", "'").trim()
            thumbnail_url = posterUrl
            genre = tags
            status = when {
                yearInfo.contains("202") || yearInfo.contains("2025") || yearInfo.contains("2026") -> SAnime.ONGOING
                yearInfo.contains("-") -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            initialized = true

            description = buildString {
                if (scoreVal != null && scoreVal > 0.0) {
                    val full = (scoreVal / 2).toInt().coerceIn(0, 5)
                    append("${"★".repeat(full)}${"☆".repeat(5 - full)} ${"%.2f".format(scoreVal)}\n\n")
                }
                if (synopsis.isNotBlank()) {
                    append(synopsis)
                }
                if (yearInfo.isNotBlank()) {
                    append("\n\n$yearInfo")
                }
            }.trim()
        }
    }

    // ============================== Episodes ==============================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val cleanUrl = anime.url.removePrefix(baseUrl)
        val path = if (cleanUrl.startsWith("/")) cleanUrl else "/$cleanUrl"
        val response = client.newCall(GET("$baseUrl$path", headers)).execute()
        val doc = response.asJsoup()
        val animeId = path.substringAfter("anime.php?", "").ifBlank { path.substringAfterLast("/") }

        val episodes = doc.select("a[href*=gate.php], a:has(div.watch2)").mapNotNull { element ->
            val id = element.id().trim()
            val gateKey = if (id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                id
            } else {
                val onclick = element.attr("onclick")
                val onmouseover = element.attr("onmouseover")
                Regex("""gate[ah]\s*\(\s*["']([a-f0-9]{32})["']""", RegexOption.IGNORE_CASE)
                    .find("$onclick $onmouseover")?.groupValues?.get(1)
                    ?: return@mapNotNull null
            }

            val epText = element.selectFirst("div.watch2")?.text()?.trim().orEmpty()
            val epNum = epText.toFloatOrNull()
                ?: Regex("""(\d+(?:\.\d+)?)""").find(epText)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""Episode\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                    .find(element.text())?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null

            SEpisode.create().apply {
                name = if (epNum % 1f == 0f) "Episode ${epNum.toInt()}" else "Episode $epNum"
                episode_number = epNum
                url = "/gate.php?key=$gateKey&anime=$animeId"
                scanlator = "Sub"
            }
        }.distinctBy { it.episode_number }

        if (episodes.isEmpty()) {
            val html = doc.html()
            val fallbackRegex = Regex("""gate[ah]\s*\(\s*["']([a-f0-9]{32})["'][\s\S]*?\bwatch2\b[^>]*>\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            return fallbackRegex.findAll(html).mapNotNull { match ->
                val gateKey = match.groupValues[1]
                val epNum = match.groupValues[2].toFloatOrNull() ?: return@mapNotNull null

                SEpisode.create().apply {
                    name = if (epNum % 1f == 0f) "Episode ${epNum.toInt()}" else "Episode $epNum"
                    episode_number = epNum
                    url = "/gate.php?key=$gateKey&anime=$animeId"
                    scanlator = "Sub"
                }
            }.toList().distinctBy { it.episode_number }.sortedByDescending { it.episode_number }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterName = "AnimeHeaven",
            hosterUrl = episode.url,
        ),
    )

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val epUrl = hoster.hosterUrl
        val gateKey = if (epUrl.contains("key=")) {
            epUrl.substringAfter("key=").substringBefore("&")
        } else {
            epUrl.substringAfterLast("/")
        }
        val animeId = epUrl.substringAfter("anime=", "")
        val animeReferer = if (animeId.isNotBlank()) "$baseUrl/anime.php?$animeId" else "$baseUrl/anime.php"

        val gateRequest = Request.Builder()
            .url("$baseUrl/gate.php")
            .headers(
                headers.newBuilder()
                    .set("Cookie", "key=$gateKey")
                    .set("Referer", animeReferer)
                    .build(),
            )
            .build()

        val response = noCookieClient.newCall(gateRequest).execute()
        val doc = response.asJsoup()

        val sourceUrls = mutableListOf<String>()

        // 1. Grab full video URLs from <source> tags inside <video> (ignores HTML comments / honeypots)
        doc.select("video source").forEach { element ->
            val src = element.absUrl("src").ifBlank { element.attr("src") }
            if (src.isNotBlank() && !src.contains("ax.animeheaven.me")) {
                sourceUrls.add(src)
            }
        }

        // 2. Fallback: grab from download anchor
        if (sourceUrls.isEmpty()) {
            val dlUrl = doc.selectFirst("a[href*=/video.mp4?]")?.absUrl("href")
            if (!dlUrl.isNullOrBlank() && !dlUrl.contains("ax.animeheaven.me")) {
                sourceUrls.add(dlUrl)
            }
        }

        // 3. Fallback: reconstruct from token match
        if (sourceUrls.isEmpty()) {
            val html = doc.html()
            val tokenMatch = Regex("""(?:https?://([a-z0-9.]+)/)?video\.mp4\?([a-f0-9]+)&([a-f0-9]+)""").find(html)
            if (tokenMatch != null) {
                val host = tokenMatch.groupValues[1].ifBlank { "ca.animeheaven.me" }
                val t1 = tokenMatch.groupValues[2]
                val t2 = tokenMatch.groupValues[3]
                val url = "https://$host/video.mp4?$t1&$t2"
                if (!url.contains("ax.animeheaven.me")) {
                    sourceUrls.add(url)
                }
            }
        }

        if (sourceUrls.isEmpty()) {
            throw Exception("Video URL not found in gate response")
        }

        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val videoHeaders = headersBuilder()
            .add("Origin", baseUrl)
            .build()

        // Deduplicate URLs while prioritizing URLs without &error
        val validUrls = sourceUrls.distinct().sortedBy { if (it.contains("&error")) 1 else 0 }

        val videos = validUrls.mapIndexedNotNull { index, url ->
            val serverHost = runCatching { URI(url).host?.substringBefore(".") }.getOrNull() ?: "server"
            val serverName = "Server ${index + 1} ($serverHost)"

            if (excludedServers.any { it.equals(serverName, ignoreCase = true) }) {
                return@mapIndexedNotNull null
            }

            Video(
                videoUrl = url,
                videoTitle = "AnimeHeaven - $serverName",
                headers = videoHeaders,
            )
        }

        return videos.sortVideos()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefServer, ignoreCase = true) },
        )
    }

    // ============================ Recommendations ========================
    override fun relatedAnimeListRequest(anime: SAnime): Request {
        val path = if (anime.url.startsWith("/")) anime.url else "/${anime.url}"
        return GET("$baseUrl$path", headers)
    }

    override fun relatedAnimeListParse(response: Response): List<SAnime> {
        val doc = response.asJsoup()
        return doc.select("div.info3 div.similarimg").mapNotNull { element ->
            parseSimilarElement(element)
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = listOf("Auto", "Server 1", "Server 2", "Server 3"),
            entryValues = listOf("auto", "Server 1", "Server 2", "Server 3"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude Servers",
            summary = "Select servers to hide",
            entries = listOf("Server 1", "Server 2", "Server 3"),
            entryValues = listOf("Server 1", "Server 2", "Server 3"),
            default = emptySet(),
        )
    }

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre / Tag",
            GENRES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = GENRES[state].second
    }

    private fun String.encodeForQuery(): String = java.net.URLEncoder.encode(this, "UTF-8")

    companion object {
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "auto"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"

        private val GENRES = listOf(
            Pair("All", ""),
            Pair("Action", "Action"),
            Pair("Adventure", "Adventure"),
            Pair("Based On A Manga", "Based On A Manga"),
            Pair("Comedy", "Comedy"),
            Pair("Cyberpunk", "Cyberpunk"),
            Pair("Demons", "Demons"),
            Pair("Drama", "Drama"),
            Pair("Ecchi", "Ecchi"),
            Pair("Fantasy", "Fantasy"),
            Pair("Game", "Game"),
            Pair("Harem", "Harem"),
            Pair("Historical", "Historical"),
            Pair("Horror", "Horror"),
            Pair("Isekai", "Isekai"),
            Pair("Japanese Mythology", "Japanese Mythology"),
            Pair("Josei", "Josei"),
            Pair("Kids", "Kids"),
            Pair("Magic", "Magic"),
            Pair("Martial Arts", "Martial Arts"),
            Pair("Mecha", "Mecha"),
            Pair("Military", "Military"),
            Pair("Music", "Music"),
            Pair("Mystery", "Mystery"),
            Pair("Ninja", "Ninja"),
            Pair("Parody", "Parody"),
            Pair("Psychological", "Psychological"),
            Pair("Reincarnation", "Reincarnation"),
            Pair("Revenge", "Revenge"),
            Pair("Rivalries", "Rivalries"),
            Pair("Romance", "Romance"),
            Pair("Samurai", "Samurai"),
            Pair("School", "School"),
            Pair("Sci-Fi", "Sci-Fi"),
            Pair("Seinen", "Seinen"),
            Pair("Shoujo", "Shoujo"),
            Pair("Shounen", "Shounen"),
            Pair("Slice of Life", "Slice of Life"),
            Pair("Space", "Space"),
            Pair("Sports", "Sports"),
            Pair("Super Power", "Super Power"),
            Pair("Supernatural", "Supernatural"),
            Pair("Thriller", "Thriller"),
            Pair("Vampire", "Vampire"),
        )
    }
}
