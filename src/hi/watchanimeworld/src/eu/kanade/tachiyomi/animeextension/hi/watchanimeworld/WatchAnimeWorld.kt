package eu.kanade.tachiyomi.animeextension.hi.watchanimeworld

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy

@Serializable
data class ServerItem(
    val language: String? = null,
    val link: String? = null,
)

@Serializable
data class ZephyrResponse(
    val videoSource: String? = null,
    val hls: Boolean? = null,
)

@Source
abstract class WatchAnimeWorld :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .addInterceptor(CloudflareInterceptor(network.client))

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    private val playlistUtils by lazy {
        PlaylistUtils(client, headers)
    }

    private val metadataFetcher by lazy {
        EpisodeMetadataFetcher(client, json)
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/?post_type=anime&order=popular&page=$page", headers)).execute().use(::parseAnimeListing)
    }

    private fun parseAnimeListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = document.select("div.listupd article, div.bsx, .listupd .bsx, div.items article, article.post").map { element ->
            parseAnimeFromElement(element)
        }.distinctBy { it.url }

        val page = response.request.url.queryParameter("page")?.toIntOrNull()
            ?: response.request.url.queryParameter("paged")?.toIntOrNull()
            ?: response.request.url.encodedPath.substringAfter("/page/").substringBefore("/").toIntOrNull()
            ?: 1

        val hasNextPage = document.select(".pagination a, .nav-links a, a.next, .hpage a.r").any {
            val href = it.attr("href")
            href.contains("/page/${page + 1}") || href.contains("page=${page + 1}") || href.contains("paged=${page + 1}")
        } || document.selectFirst(".hpage a.r, a.next, .pagination .next") != null
        return AnimesPage(animeList, hasNextPage)
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/?post_type=anime&order=update&page=$page", headers)).execute().use(::parseAnimeListing)
    }

    // =========================== Anime Details & Episodes ============================

    private fun SAnime.fullUrl() = if (url.startsWith("http")) url else baseUrl + url
    private fun SEpisode.fullUrl() = if (url.startsWith("http")) url else baseUrl + url

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val (document, urlPath) = client.newCall(GET(anime.fullUrl(), headers)).execute().use { response ->
            response.asJsoup() to response.request.url.encodedPath
        }

        val updatedAnime = if (fetchDetails) {
            val details = parseAnimeDetails(document)
            val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, true)
            if (loadDescriptions && (details.description.isNullOrBlank() || details.description!!.length < 30)) {
                try {
                    val synopsis = metadataFetcher.fetchAnimeSynopsis(details.title)
                    if (!synopsis.isNullOrBlank()) {
                        details.description = synopsis
                    }
                } catch (_: Exception) {}
            }
            details
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val parsedEpisodes = parseEpisodeList(document, urlPath)
            val loadThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
            val loadTitles = preferences.getBoolean(PREF_LOAD_TITLES_KEY, true)
            val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, true)

            if (!loadThumbnails && !loadTitles && !loadDescriptions) {
                parsedEpisodes
            } else {
                try {
                    val metadataMap = metadataFetcher.fetch(
                        malId = "",
                        animeTitle = updatedAnime.title.ifBlank { anime.title },
                        fallbackThumbnailUrl = updatedAnime.thumbnail_url ?: anime.thumbnail_url,
                    )
                    if (metadataMap.isEmpty()) {
                        parsedEpisodes
                    } else {
                        parsedEpisodes.map { episode ->
                            val num = episode.episode_number.toInt()
                            val meta = metadataMap[num] ?: return@map episode
                            episode.apply {
                                if (loadThumbnails && !meta.thumbnailUrl.isNullOrEmpty() && (preview_url.isNullOrEmpty() || preview_url!!.contains("SiteTitle"))) {
                                    preview_url = meta.thumbnailUrl
                                }
                                if (loadDescriptions && !meta.description.isNullOrEmpty()) {
                                    summary = meta.description
                                }
                                if (loadTitles && !meta.title.isNullOrBlank()) {
                                    val seasonPrefix = if (name.startsWith("S")) name.substringBefore(" - ") + " - " else ""
                                    val epPad = if (num > 0) num.toString().padStart(2, '0') else num.toString()
                                    name = "${seasonPrefix}Ep. $epPad - ${meta.title}"
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    parsedEpisodes
                }
            }
        } else {
            episodes
        }

        SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchAnimeRequest(page, query, filters)).execute().use(::parseAnimeListing)
    }

    private fun buildSearchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = if (query.isNotBlank()) {
        GET("$baseUrl/page/$page/?s=$query", headers)
    } else {
        val language = filters.filterIsInstance<LanguageFilter>().firstOrNull()?.getSelectedValue() ?: ""
        if (language.isNotEmpty()) {
            GET("$baseUrl/language/$language/page/$page/", headers)
        } else {
            val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val order = filters.filterIsInstance<OrderFilter>().firstOrNull()?.getSelectedValue() ?: ""

            val urlBuilder = "$baseUrl/".toHttpUrl().newBuilder()
                .addQueryParameter("post_type", "anime")
                .addQueryParameter("page", page.toString())

            if (genre.isNotEmpty()) {
                urlBuilder.addQueryParameter("genre[]", genre)
            }
            if (status.isNotEmpty()) {
                urlBuilder.addQueryParameter("status", status)
            }
            if (type.isNotEmpty()) {
                urlBuilder.addQueryParameter("type", type)
            }
            if (order.isNotEmpty()) {
                urlBuilder.addQueryParameter("order", order)
            } else {
                urlBuilder.addQueryParameter("order", "popular")
            }

            GET(urlBuilder.build().toString(), headers)
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Filters are ignored on text search"),
        GenreFilter(),
        StatusFilter(),
        TypeFilter(),
        OrderFilter(),
        LanguageFilter(),
    )

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            GENRES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue(): String = GENRES[state].second
    }

    private class StatusFilter :
        AnimeFilter.Select<String>(
            "Status",
            STATUSES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue(): String = STATUSES[state].second
    }

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            TYPES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue(): String = TYPES[state].second
    }

    private class OrderFilter :
        AnimeFilter.Select<String>(
            "Order by",
            ORDERS.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue(): String = ORDERS[state].second
    }

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Audio Language",
            LANGUAGES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue(): String = LANGUAGES[state].second
    }

    // =========================== Anime Details ============================

    private fun parseAnimeDetails(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst(".entry-title, h1.entry-title, h1")?.text()?.trim() ?: ""
        description = document.selectFirst(".description p, .wp-content p, #info p, .description")?.text()?.trim() ?: ""
        genre = document.select(".genres a, .sgeneros a").joinToString { it.text().trim() }
        val posterImg = document.selectFirst("article.post.single img, article.single img, .bd article.post img, .poster img, img[alt^='Image ']:not(.custom-logo)")
        val rawThumb = posterImg?.attr("abs:src")?.takeIf { it.isNotBlank() && !it.contains("SiteTitle") && !it.contains("AWI-SiteTitle") }
            ?: posterImg?.attr("abs:data-src")?.takeIf { it.isNotBlank() && !it.contains("SiteTitle") && !it.contains("AWI-SiteTitle") }
            ?: posterImg?.attr("src")?.takeIf { it.isNotBlank() && !it.contains("SiteTitle") && !it.contains("AWI-SiteTitle") } ?: ""
        thumbnail_url = when {
            rawThumb.startsWith("//") -> "https:$rawThumb"
            rawThumb.startsWith("/") -> baseUrl + rawThumb
            else -> rawThumb
        }
        status = SAnime.UNKNOWN
        initialized = true
    }

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = false

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val document = client.newCall(GET(anime.fullUrl(), headers)).execute().use { it.asJsoup() }
        val related = document.select("div.bixbox:has(h3:contains(Recommended)) article.bs").map { element ->
            parseAnimeFromElement(element)
        }.distinctBy { it.url }
        listOfNotNull(related.takeIf { it.isNotEmpty() }?.let { Related("Recommended", it) })
    }

    // ============================== Episodes ==============================

    private fun parseEpisodeList(document: Document, urlPath: String): List<SEpisode> {
        if (urlPath.contains("/movies/")) {
            return listOf(
                SEpisode.create().apply {
                    url = urlPath
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        val episodes = mutableListOf<SEpisode>()
        episodes.addAll(parseEpisodesFromHtml(document))

        // Check for other seasons
        val seasonLinks = document.select(".choose-season .sel-temp a")
        if (seasonLinks.size > 1) {
            val postId = seasonLinks.firstOrNull()?.attr("data-post")
            if (!postId.isNullOrEmpty()) {
                val currentSeason = document.selectFirst(".n_s")?.text()?.trim()?.toIntOrNull() ?: 1

                val otherSeasonEpisodes = seasonLinks.filter { link ->
                    val seasonNum = link.attr("data-season").toIntOrNull() ?: 0
                    seasonNum != currentSeason
                }.parallelCatchingFlatMapBlocking { link ->
                    val seasonNum = link.attr("data-season")
                    val ajaxUrl = "$baseUrl/wp-admin/admin-ajax.php?action=action_select_season&season=$seasonNum&post=$postId"
                    try {
                        val ajaxResponse = client.newCall(GET(ajaxUrl, headers)).execute()
                        val ajaxHtml = ajaxResponse.bodyString()
                        val ajaxDoc = org.jsoup.Jsoup.parse(ajaxHtml, baseUrl)
                        parseEpisodesFromHtml(ajaxDoc)
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
                episodes.addAll(otherSeasonEpisodes)
            }
        }

        return episodes.sortedWith(
            compareByDescending<SEpisode> { ep ->
                val name = ep.name
                if (name.startsWith("S")) {
                    name.substringAfter("S").substringBefore(" ").toIntOrNull() ?: 1
                } else {
                    1
                }
            }.thenByDescending { it.episode_number },
        )
    }

    private fun parseEpisodesFromHtml(document: Document): List<SEpisode> {
        val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
        val listItems = document.select("div.eplister ul li, div.eplister li, #episode_by_temp li, ul.bxcl li")
        if (listItems.isNotEmpty()) {
            return listItems.mapNotNull { li ->
                val link = li.selectFirst("a") ?: return@mapNotNull null
                val numEpi = li.selectFirst("span.num-epi, .epl-num")?.text()?.trim() ?: ""
                val titleText = li.selectFirst(".entry-title, .epl-title")?.text()?.trim() ?: ""

                val match = EPISODE_NUM_REGEX.find(numEpi)
                val episodeNum = match?.groupValues?.get(2)?.toFloatOrNull()
                    ?: numEpi.substringAfter("x").toFloatOrNull()
                    ?: numEpi.toFloatOrNull()
                    ?: 0f

                val seasonVal = match?.groupValues?.get(1)?.toIntOrNull()
                    ?: numEpi.substringBefore("x").toIntOrNull()

                val epInt = episodeNum.toInt()
                val isWhole = episodeNum == epInt.toFloat()
                val epPad = if (isWhole) epInt.toString().padStart(2, '0') else episodeNum.toString()

                val displayTitle = when {
                    titleText.isNotBlank() && !titleText.contains(numEpi, ignoreCase = true) -> {
                        if (seasonVal != null && seasonVal > 1) "S$seasonVal - Ep. $epPad - $titleText" else "Ep. $epPad - $titleText"
                    }

                    seasonVal != null && seasonVal > 1 -> "S$seasonVal - Ep. $epPad"

                    else -> "Ep. $epPad"
                }

                SEpisode.create().apply {
                    val rawHref = link.attr("href").takeIf { it.startsWith("/") }
                        ?: link.attr("abs:href").substringAfter(baseUrl)
                    url = rawHref
                    name = displayTitle
                    episode_number = episodeNum

                    val img = li.selectFirst("img")
                    val imgUrl = img?.attr("abs:data-src")?.takeIf { it.isNotBlank() }
                        ?: img?.attr("abs:src")?.takeIf { it.isNotBlank() }
                        ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
                        ?: img?.attr("src") ?: ""
                    val finalImgUrl = when {
                        imgUrl.startsWith("//") -> "https:$imgUrl"
                        imgUrl.startsWith("/") -> baseUrl + imgUrl
                        else -> imgUrl
                    }
                    preview_url = if (showThumbnails && finalImgUrl.isNotBlank()) finalImgUrl else null
                }
            }
        }
        val oldArticles = document.select("article.episodes, li:has(a[href*='-episode-'])")
        return oldArticles.mapNotNull { article ->
            val link = article.selectFirst("a.lnk-blk, a") ?: return@mapNotNull null
            val numEpi = article.selectFirst("span.num-epi, .epl-num")?.text()?.trim() ?: ""
            val titleText = article.selectFirst(".entry-title, .epl-title")?.text()?.trim() ?: ""

            val match = EPISODE_NUM_REGEX.find(numEpi)
            val episodeNum = match?.groupValues?.get(2)?.toFloatOrNull() ?: 0f

            val seasonVal = match?.groupValues?.get(1)?.toIntOrNull()
            val epVal = match?.groupValues?.get(2)?.toIntOrNull()

            val epInt = epVal ?: episodeNum.toInt()
            val isWhole = epVal != null || episodeNum == epInt.toFloat()
            val epPad = if (isWhole) epInt.toString().padStart(2, '0') else episodeNum.toString()

            val displayTitle = when {
                titleText.isNotBlank() && !titleText.contains(numEpi, ignoreCase = true) -> titleText
                seasonVal != null -> "S$seasonVal - Ep. $epPad"
                else -> "Ep. $epPad"
            }

            SEpisode.create().apply {
                val rawHref = link.attr("href").takeIf { it.startsWith("/") }
                    ?: link.attr("abs:href").substringAfter(baseUrl)
                url = rawHref
                name = displayTitle
                episode_number = episodeNum
            }
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val (html, episodeUrl) = client.newCall(GET(episode.fullUrl(), headers)).execute().use { response ->
            response.bodyString() to response.request.url.toString()
        }
        val doc = org.jsoup.Jsoup.parse(html, episodeUrl)
        val hosters = mutableListOf<Hoster>()

        val seenUrls = mutableSetOf<String>()

        // 1. Extract Zephyrix / ZPP Player sources from select.mirror (Base64 encoded iframes)
        doc.select("select.mirror option, select#mirror option").forEach { option ->
            val optVal = option.attr("value").trim()
            val optText = option.text().trim()
            if (optVal.isNotBlank() && !optText.contains("Select", ignoreCase = true)) {
                try {
                    val decodedBytes = android.util.Base64.decode(optVal, android.util.Base64.DEFAULT)
                    val decodedIframe = String(decodedBytes, Charsets.UTF_8)
                    val iframeSrc = org.jsoup.Jsoup.parse(decodedIframe).selectFirst("iframe")?.attr("src")
                    if (!iframeSrc.isNullOrBlank()) {
                        val finalSrc = if (iframeSrc.startsWith("//")) {
                            "https:$iframeSrc"
                        } else if (iframeSrc.startsWith("/")) {
                            "$baseUrl$iframeSrc"
                        } else {
                            iframeSrc
                        }
                        if (seenUrls.add(finalSrc)) {
                            val serverName = if (optText.isBlank() || optText.equals("Default Server", ignoreCase = true)) {
                                "Zephyrix"
                            } else {
                                optText
                            }
                            hosters.add(
                                Hoster(
                                    hosterName = serverName,
                                    hosterUrl = "zpp|Multi|$finalSrc|$episodeUrl",
                                ),
                            )
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 2. Extract Zephyr / Zephyrix player sources
        val zephyrIframes = doc.select("iframe").mapNotNull {
            it.attr("data-src").takeIf { s -> s.isNotBlank() } ?: it.attr("src").takeIf { s -> s.isNotBlank() }
        }.filter { "zephyr" in it.lowercase() || "zephyrix" in it.lowercase() || "/video/" in it || "zpp" in it.lowercase() }

        zephyrIframes.forEachIndexed { index, iframeUrl ->
            val finalIframe = if (iframeUrl.startsWith("//")) {
                "https:$iframeUrl"
            } else if (iframeUrl.startsWith("/")) {
                "$baseUrl$iframeUrl"
            } else {
                iframeUrl
            }
            if (seenUrls.add(finalIframe)) {
                val type = if ("zpp" in finalIframe.lowercase()) "zpp" else "zephyr"
                val suffix = if (zephyrIframes.size > 1) " ${index + 1}" else ""
                hosters.add(
                    Hoster(
                        hosterName = "Zephyrix$suffix",
                        hosterUrl = "$type|Multi|$finalIframe|$episodeUrl",
                    ),
                )
            }
        }

        // 3. Extract /api/player1.php?data= encoded server list
        val player1Match = PLAYER1_REGEX.find(html)
        if (player1Match != null) {
            try {
                val encodedData = player1Match.groupValues[1]
                val decodedBytes = android.util.Base64.decode(encodedData, android.util.Base64.DEFAULT)
                val decodedStr = String(decodedBytes, Charsets.UTF_8)
                val servers = json.decodeFromString<List<ServerItem>>(decodedStr)

                servers.forEach { server ->
                    val link = server.link ?: return@forEach
                    val lang = server.language ?: "Unknown"
                    val isAbyss = "abysscdn.com" in link || "hydraxcdn.biz" in link || "short.icu" in link ||
                        "embedplayabyss.top" in link || "abyssplayer.com" in link || "playabyss.top" in link ||
                        "short.ink" in link || "abyss" in lang.lowercase() || "hydrax" in lang.lowercase()
                    val serverName = if (isAbyss) "Abyss ($lang)" else "Server ($lang)"
                    val type = if (isAbyss) "abyss" else "m3u8"
                    hosters.add(
                        Hoster(
                            hosterName = serverName,
                            hosterUrl = "$type|$lang|$link|$episodeUrl",
                        ),
                    )
                }
            } catch (_: Exception) {}
        }

        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val excludedTypes = preferences.getStringSet(PREF_EXCLUDE_TYPE_KEY, emptySet()) ?: emptySet()

        hosters.filter { hoster ->
            val nameLower = hoster.hosterName.lowercase()
            val matchesExclude = excludedServers.any { nameLower.contains(it.lowercase()) }
            val matchesType = excludedTypes.any { nameLower.contains(it.lowercase()) }
            !matchesExclude && !matchesType
        }.distinctBy { it.hosterName }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val parts = hoster.hosterUrl.split("|")
        if (parts.size < 4) return@withContext emptyList()

        val type = parts[0]
        val lang = parts[1]
        val link = parts[2]
        val episodeUrl = parts[3]

        try {
            when (type) {
                "zpp" -> {
                    extractZppPlayer(link, episodeUrl)
                }

                "zephyr", "zephyrflick" -> {
                    extractZephyr(link, episodeUrl, lang)
                }

                "abyss" -> {
                    AbyssExtractor(client, playlistUtils)
                        .videosFromUrl(link, referer = episodeUrl, prefix = "$lang - ")
                }

                "m3u8" -> {
                    extractM3u8(link, episodeUrl, lang)
                }

                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun extractM3u8(link: String, episodeUrl: String, lang: String): List<Video> {
        val serverResponse = client.newCall(
            GET(link, headers.newBuilder().set("Referer", episodeUrl).build()),
        ).execute()
        val serverHtml = serverResponse.bodyString()

        val m3u8Matches = M3U8_REGEX.findAll(serverHtml).map { it.value }.toList()
        val distinctM3u8s = m3u8Matches.distinct()

        return distinctM3u8s.flatMap { m3u8Url ->
            if (m3u8Url.contains("master.m3u8") || m3u8Url.contains("playlist.m3u8")) {
                try {
                    playlistUtils.extractFromHls(
                        playlistUrl = m3u8Url,
                        referer = link,
                        masterHeaders = headers.newBuilder().set("Referer", link).build(),
                        videoHeaders = headers.newBuilder().set("Referer", link).build(),
                        videoNameGen = { quality -> "$lang - $quality" },
                    )
                } catch (e: Exception) {
                    listOf(
                        Video(
                            videoUrl = m3u8Url,
                            videoTitle = "$lang - Auto",
                            headers = headers.newBuilder().set("Referer", link).build(),
                        ),
                    )
                }
            } else {
                listOf(
                    Video(
                        videoUrl = m3u8Url,
                        videoTitle = "$lang - Auto",
                        headers = headers.newBuilder().set("Referer", link).build(),
                    ),
                )
            }
        }
    }

    private fun extractZephyr(iframeUrl: String, episodeUrl: String, lang: String): List<Video> {
        val zephyrMatch = ZEPHYR_HASH_REGEX.find(iframeUrl) ?: return emptyList()
        val videoId = zephyrMatch.groupValues[1]
        val iframeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()

        val iframeResponse = client.newCall(
            okhttp3.Request.Builder()
                .url(iframeUrl)
                .headers(iframeHeaders)
                .build(),
        ).execute()

        val iframeHtml = iframeResponse.bodyString()
        val cookies = iframeResponse.headers("Set-Cookie")
        val cookieHeader = cookies.joinToString("; ") { it.substringBefore(";") }

        val formBody = okhttp3.FormBody.Builder()
            .add("hash", videoId)
            .add("r", episodeUrl)
            .build()

        val host = try {
            iframeUrl.toHttpUrl().host
        } catch (_: Exception) {
            "play.zephyrix.top"
        }
        val origin = "https://$host"

        val zephyrHeadersBuilder = headers.newBuilder()
            .set("Referer", iframeUrl)
            .set("Origin", origin)
            .set("X-Requested-With", "XMLHttpRequest")
        if (cookieHeader.isNotEmpty()) {
            zephyrHeadersBuilder.set("Cookie", cookieHeader)
        }
        val zephyrHeaders = zephyrHeadersBuilder.build()

        val zephyrResponse = client.newCall(
            okhttp3.Request.Builder()
                .url("$origin/player/index.php?data=$videoId&do=getVideo")
                .post(formBody)
                .headers(zephyrHeaders)
                .build(),
        ).execute()

        val zephyrData = zephyrResponse.parseAs<ZephyrResponse>()
        val streamUrl = zephyrData.videoSource ?: return emptyList()

        val subtitles = mutableListOf<Track>()
        try {
            val subtitleMatch = SUBTITLE_REGEX.find(iframeHtml)
            if (subtitleMatch != null) {
                val subtitleData = subtitleMatch.groupValues[1]
                subtitleData.split("\n").map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
                    val partsMatch = SUBTITLE_LINE_REGEX.find(line)
                    if (partsMatch != null) {
                        val langName = partsMatch.groupValues[1]
                        val subUrl = partsMatch.groupValues[2].trim()
                        subtitles.add(Track(subUrl, langName))
                    }
                }
            }
        } catch (e: Exception) {
            // Ignore
        }

        val streamHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()

        return if (streamUrl.contains(".m3u8")) {
            try {
                playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "$origin/",
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    videoNameGen = { quality -> "Zephyr - $quality" },
                    subtitleList = subtitles,
                )
            } catch (e: Exception) {
                listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "Zephyr - Auto",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        } else {
            listOf(
                Video(
                    videoUrl = streamUrl,
                    videoTitle = "Zephyr - Auto",
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    private fun extractZppPlayer(playerUrl: String, episodeUrl: String): List<Video> {
        return try {
            val response = client.newCall(
                GET(playerUrl, headersBuilder().set("Referer", episodeUrl).build()),
            ).execute()
            val html = response.bodyString()
            val hlsMatch = Regex("""SRC\s*=\s*["']([^"']+)["']""").find(html)
                ?: Regex("""["'](https?://[^"']+/hls/[^"']+)["']""").find(html)
                ?: Regex("""["'](https?://[^"']+/wp-json/zpp/v1/hls[^"']+)["']""").find(html)

            val hlsUrl = hlsMatch?.groupValues?.get(1)?.replace("\\", "") ?: return emptyList()

            val hlsResponse = client.newCall(
                GET(hlsUrl, headersBuilder().set("Referer", playerUrl).build()),
            ).execute()
            val hlsBody = hlsResponse.bodyString()
            if (!hlsBody.contains("#EXTM3U") && !hlsBody.contains("#EXT-X-STREAM-INF")) {
                return emptyList()
            }

            playlistUtils.extractFromHls(
                playlistUrl = hlsUrl,
                referer = playerUrl,
                videoNameGen = { q -> "WatchAnimeWorld - $q" },
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val lang = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(server, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(lang, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = PREF_SERVER_TITLE,
            entries = PREF_SERVER_ENTRIES,
            entryValues = PREF_SERVER_VALUES,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = PREF_TYPE_TITLE,
            entries = PREF_TYPE_ENTRIES,
            entryValues = PREF_TYPE_VALUES,
            default = PREF_TYPE_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = PREF_QUALITY_TITLE,
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_ENTRIES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude Servers",
            summary = "Select servers to exclude from the video list",
            entries = listOf("Zephyrix", "Zephyr", "Abyss"),
            entryValues = listOf("Zephyrix", "Zephyr", "Abyss"),
            default = emptySet(),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_TYPE_KEY,
            title = "Exclude Types (Languages)",
            summary = "Select audio languages to exclude from the video list",
            entries = listOf("Hindi", "English", "Japanese"),
            entryValues = listOf("Hindi", "English", "Japanese"),
            default = emptySet(),
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            title = PREF_SHOW_THUMBNAILS_TITLE,
            summary = PREF_SHOW_THUMBNAILS_SUMMARY,
            default = true,
        )
        screen.addSwitchPreference(
            key = PREF_LOAD_TITLES_KEY,
            title = PREF_LOAD_TITLES_TITLE,
            summary = PREF_LOAD_TITLES_SUMMARY,
            default = true,
        )
        screen.addSwitchPreference(
            key = PREF_LOAD_DESCRIPTIONS_KEY,
            title = PREF_LOAD_DESCRIPTIONS_TITLE,
            summary = PREF_LOAD_DESCRIPTIONS_SUMMARY,
            default = true,
        )
    }

    // ============================ Utilities ===============================

    private fun parseAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val titleElement = element.selectFirst(".entry-title, h2, h3, .tt")
        val linkElement = element.selectFirst("a.lnk-blk, a")
        title = titleElement?.text()?.trim() ?: linkElement?.attr("title")?.trim() ?: ""

        val relativeUrl = linkElement?.attr("href")?.takeIf { it.startsWith("/") }
            ?: (linkElement?.attr("abs:href") ?: "").substringAfter(baseUrl)

        url = relativeUrl

        val imgElement = element.selectFirst("img")
        thumbnail_url = imgElement?.attr("abs:data-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("abs:src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("src") ?: ""
    }

    companion object {
        private val EPISODE_NUM_REGEX by lazy { Regex("""(\d+)x(\d+)""") }
        private val PLAYER1_REGEX by lazy { Regex("""/api/player1\.php\?data=([A-Za-z0-9+/=]+)""") }
        private val M3U8_REGEX by lazy { Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)""", RegexOption.IGNORE_CASE) }
        private val ZEPHYR_HASH_REGEX by lazy { Regex("""(?:/video/|[?&]id=)([a-f0-9]+)""") }
        private val SUBTITLE_REGEX by lazy { Regex("""var playerjsSubtitle = "([^"]+)"""") }
        private val SUBTITLE_LINE_REGEX by lazy { Regex("""\[([^\]]+)\](.+)""") }
        private val EPISODE_SLUG_REGEX by lazy { Regex("""^(.+?)-(\d+)(?:x|-)(\d+)$""", RegexOption.IGNORE_CASE) }

        private val GENRES = listOf(
            Pair("All", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Comedy", "comedy"),
            Pair("Drama", "drama"),
            Pair("Ecchi", "ecchi"),
            Pair("Fantasy", "fantasy"),
            Pair("Hentai", "hentai"),
            Pair("Horror", "horror"),
            Pair("Mahou Shoujo", "mahou-shoujo"),
            Pair("Mecha", "mecha"),
            Pair("Music", "music"),
            Pair("Mystery", "mystery"),
            Pair("Psychological", "psychological"),
            Pair("Romance", "romance"),
            Pair("Sci-Fi", "sci-fi"),
            Pair("Shounen", "shounen"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Sports", "sports"),
            Pair("Supernatural", "supernatural"),
            Pair("Thriller", "thriller"),
        )

        private val STATUSES = listOf(
            Pair("All", ""),
            Pair("Ongoing", "ongoing"),
            Pair("Completed", "completed"),
            Pair("Upcoming", "upcoming"),
            Pair("Hiatus", "hiatus"),
        )

        private val TYPES = listOf(
            Pair("All", ""),
            Pair("TV Series", "tv"),
            Pair("OVA", "ova"),
            Pair("Movie", "movie"),
            Pair("Live Action", "live action"),
            Pair("Special", "special"),
            Pair("BD", "bd"),
            Pair("ONA", "ona"),
            Pair("Music", "music"),
        )

        private val ORDERS = listOf(
            Pair("Popular", "popular"),
            Pair("Latest Update", "update"),
            Pair("Latest Added", "latest"),
            Pair("Rating", "rating"),
            Pair("A-Z", "title"),
            Pair("Z-A", "titlereverse"),
        )

        private val LANGUAGES = listOf(
            Pair("All", ""),
            Pair("Bengali", "bengali"),
            Pair("Chinese", "chinese"),
            Pair("English", "english"),
            Pair("Hindi", "hindi"),
            Pair("Japanese", "japanese"),
            Pair("Kannada", "kannada"),
            Pair("Malayalam", "malayalam"),
            Pair("Tamil", "tamil"),
            Pair("Telugu", "telugu"),
        )

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_TITLE = "Preferred Server"
        private const val PREF_SERVER_DEFAULT = "Zephyrix"
        private val PREF_SERVER_ENTRIES = listOf("Zephyrix", "Zephyr", "Abyss")
        private val PREF_SERVER_VALUES = listOf("Zephyrix", "Zephyr", "Abyss")

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_TITLE = "Preferred Audio Language"
        private const val PREF_TYPE_DEFAULT = "English"
        private val PREF_TYPE_ENTRIES = listOf("Hindi", "English", "Japanese")
        private val PREF_TYPE_VALUES = listOf("Hindi", "English", "Japanese")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p")

        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val PREF_EXCLUDE_TYPE_KEY = "pref_exclude_type"

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_SHOW_THUMBNAILS_TITLE = "Show episode thumbnails"
        private const val PREF_SHOW_THUMBNAILS_SUMMARY = "Fetch and display preview images in the episode list."

        private const val PREF_LOAD_TITLES_KEY = "pref_load_titles"
        private const val PREF_LOAD_TITLES_TITLE = "Enrich episode titles"
        private const val PREF_LOAD_TITLES_SUMMARY = "Fetch episode titles from AniList/TMDB/Kitsu"

        private const val PREF_LOAD_DESCRIPTIONS_KEY = "pref_load_descriptions"
        private const val PREF_LOAD_DESCRIPTIONS_TITLE = "Enrich episode descriptions & summaries"
        private const val PREF_LOAD_DESCRIPTIONS_SUMMARY = "Fetch per-episode synopses & descriptions from AniList/TMDB/Kitsu"
    }
}
