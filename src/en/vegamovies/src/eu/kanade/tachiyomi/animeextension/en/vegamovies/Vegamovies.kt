package eu.kanade.tachiyomi.animeextension.en.vegamovies

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.lib.unpacker.autoUnpacker
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder

@Source
abstract class Vegamovies :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(CloudflareInterceptor(network.client))

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = if (page > 1) "$baseUrl/page/$page/" else "$baseUrl/"
        val response = client.newCall(GET(url, headers)).execute()
        return parseAnimeListPage(response, page)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    private fun parseAnimeListPage(response: Response, page: Int): AnimesPage {
        val doc = response.asJsoup()
        val hasNext = doc.select(".wp-pagenavi a[href*=/page/${page + 1}/]").isNotEmpty()
        return AnimesPage(parseAnimeList(doc), hasNext)
    }

    private fun parseSearchPage(response: Response, page: Int): AnimesPage {
        val doc = response.asJsoup()
        val animeList = parseAnimeList(doc)
        // DLE search pagination is JS-driven: javascript:list_submit(N).
        // Next page exists when a link targeting page + 1 is present.
        val hasNext = doc.select("a[onclick*=list_submit]").any { el ->
            Regex("""list_submit\((\d+)\)""").find(el.attr("onclick"))
                ?.groupValues?.get(1)?.toIntOrNull() == page + 1
        }
        return AnimesPage(animeList, hasNext)
    }

    private fun parseAnimeList(doc: Document): List<SAnime> {
        return doc.select("article.post-item, div.post-item").mapNotNull { element ->
            val linkEl = element.selectFirst("h3.entry-title a, a.blog-img, a") ?: return@mapNotNull null
            val href = linkEl.attr("href")
            if (href.isBlank() || href == "$baseUrl/" || href.contains("#")) return@mapNotNull null

            val titleText = linkEl.attr("title").ifEmpty { linkEl.text() }
            val imgEl = element.selectFirst("img.blog-picture, img")
            val imgUrl = imgEl?.attr("abs:src")?.ifEmpty { imgEl.attr("src") }

            SAnime.create().apply {
                title = titleText.trim()
                setUrlWithoutDomain(href)
                thumbnail_url = imgUrl
                fetch_type = FetchType.Episodes
            }
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            // Site runs DataLife Engine: WP-style /?s= URLs ignore the query
            // and return the homepage. Use the DLE search endpoint instead.
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = if (page > 1) {
                val resultFrom = (page - 1) * 25 + 1
                "$baseUrl/?do=search&subaction=search&story=$encodedQuery&search_start=$page&result_from=$resultFrom"
            } else {
                "$baseUrl/?do=search&subaction=search&story=$encodedQuery"
            }
            val response = client.newCall(GET(url, headers)).execute()
            return parseSearchPage(response, page)
        }

        var categoryUrl: String? = null
        for (filter in filters) {
            when (filter) {
                is CategoryFilter -> {
                    if (!filter.isDefault()) {
                        categoryUrl = filter.toUriPart()
                    }
                }

                else -> {}
            }
        }

        val url = if (!categoryUrl.isNullOrBlank()) {
            if (page > 1) "$baseUrl/$categoryUrl/page/$page/" else "$baseUrl/$categoryUrl/"
        } else {
            if (page > 1) "$baseUrl/page/$page/" else "$baseUrl/"
        }

        val response = client.newCall(GET(url, headers)).execute()
        return parseAnimeListPage(response, page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
        CategoryFilter(),
    )

    // ============================== Filters ===============================
    private open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(
        displayName,
        vals.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart() = vals[state].second
        fun isDefault() = state == 0
    }

    private class CategoryFilter :
        UriPartFilter(
            "Category / Type",
            arrayOf(
                Pair("All", ""),
                Pair("Bollywood Movies", "bollywood-movies"),
                Pair("Hollywood Movies", "hollywood-movies"),
                Pair("Dual Audio", "dual-audio-hindi-english-movies"),
                Pair("Web Series (Hindi)", "tv-shows/web-series-hindi"),
                Pair("TV Series (Dubbed)", "tv-shows/hindi-dubbed-tv-shows"),
                Pair("South Indian Dubbed", "dual-audio-hindi-english-movies/south-indian-dubbed-movies-download"),
                Pair("1080p Bollywood", "bollywood-movies/1080p-bollywood-movies-dvdrip-brrip"),
                Pair("720p Bollywood", "bollywood-movies/720p-bollywood-movies-dvdrip-brrip"),
                Pair("300MB Bollywood", "bollywood-movies/bollywood-movies-300mb"),
                Pair("1080p Hollywood", "hollywood-movies/1080p-hollywood-movies-dvdrip-brrip"),
                Pair("720p Hollywood", "hollywood-movies/720p-hollywood-movies-dvdrip-brrip"),
                Pair("1080p Dual Audio", "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-mkv-1080p"),
                Pair("720p Dual Audio", "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-mkv-720p"),
                Pair("300MB Dual Audio", "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-300mb"),
            ),
        )

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val response = client.newCall(GET("$baseUrl${anime.url}", headers)).execute()
        val doc = response.asJsoup()
        val updatedAnime = if (fetchDetails) parseAnimeDetails(doc, anime) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodeList(doc, anime) else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseAnimeDetails(doc: Document, anime: SAnime): SAnime {
        val titleText = doc.selectFirst("h1.entry-title, h3.entry-title")?.text()?.trim() ?: anime.title
        val thumbnail = doc.selectFirst(
            "div.entry-content img[src*=/covers/], div.entry-content img[src*=/uploads/], img.blog-picture",
        )?.attr("abs:src") ?: anime.thumbnail_url

        val content = doc.selectFirst("div.entry-content")

        // Scrape <strong>Label:</strong> value pairs from the Movie Info block
        val infoMap = mutableMapOf<String, String>()
        content?.select("p")?.forEach { p ->
            p.select("strong").forEach { strong ->
                val label = strong.text().trimEnd(':').trim().lowercase()
                val value = strong.nextSibling()?.toString()
                    ?.removePrefix(":")?.removePrefix(" -")?.trim()
                if (label.isNotBlank() && !value.isNullOrBlank()) {
                    infoMap.putIfAbsent(label, value)
                }
            }
            val text = p.text()
            mapOf(
                "imdb rating" to "imdb rating",
                "movie name" to "movie name",
                "language" to "language",
                "original language" to "original language",
                "release year" to "release year",
                "format" to "format",
                "size" to "size",
                "runtime" to "runtime",
                "quality" to "quality",
                "genres" to "genres",
                "cast" to "cast",
            ).forEach { (key, mapKey) ->
                if (text.contains(key, ignoreCase = true) && !infoMap.containsKey(mapKey)) {
                    val value = text.substringAfter(":", "").trim().trimStart('-', ' ')
                    if (value.isNotBlank()) infoMap[mapKey] = value
                }
            }
        }

        // Plot — the h3 "SYNOPSIS/PLOT" heading followed by a <p>
        var plotText: String? = null
        content?.select("h3")?.forEach { h3 ->
            if (h3.text().contains("SYNOPSIS", ignoreCase = true) || h3.text().contains("PLOT", ignoreCase = true)) {
                plotText = h3.nextElementSibling()?.text()?.trim()?.takeIf { it.isNotBlank() }
            }
        }

        val genreText = infoMap["genres"]
            ?: doc.select("div.entry-content a[href*=/category/], div.entry-content a[href*=/genre/]")
                .joinToString(", ") { it.text() }.ifBlank { null }

        return SAnime.create().apply {
            url = anime.url
            title = titleText
            thumbnail_url = thumbnail
            genre = genreText
            status = SAnime.COMPLETED
            description = buildString {
                if (!plotText.isNullOrBlank()) {
                    append(plotText)
                    append("\n\n")
                }
                (infoMap["imdb rating"] ?: infoMap["imdb"])?.let { append("IMDb Rating: $it\n") }
                infoMap["movie name"]?.let { append("Movie Name: $it\n") }
                infoMap["release year"]?.let { append("Release Year: $it\n") }
                infoMap["format"]?.let { append("Format: $it\n") }
                infoMap["size"]?.let { append("Size: $it\n") }
                infoMap["runtime"]?.let { append("Runtime: ${it.removeSuffix("minutes").trim()} min\n") }
                (infoMap["language"] ?: infoMap["original language"])?.let { append("Language: $it\n") }
                infoMap["quality"]?.let { append("Quality: $it\n") }
                genreText?.let { append("Genres: $it\n") }
                infoMap["cast"]?.let { append("Cast: $it\n") }
            }.trim()
        }
    }

    // Parse multi-season & multi-episode TV series & movies from post DOM HTML.
    private fun parseEpisodeList(doc: Document, anime: SAnime): List<SEpisode> {
        val pageText = doc.selectFirst("div.entry-content")?.text() ?: ""
        val audioTag = when {
            pageText.contains("Dual Audio", ignoreCase = true) -> "Dual Audio"
            pageText.contains("Multi Audio", ignoreCase = true) -> "Multi Audio"
            pageText.contains("Hindi", ignoreCase = true) -> "Hindi"
            else -> "Original"
        }

        val content = doc.selectFirst("div.entry-content") ?: return emptyList()
        val postHtml = content.html()

        val seasonRegex = Regex("""Season\s*(\d+)|\bS(\d+)\b""", RegexOption.IGNORE_CASE)
        val sMatch = seasonRegex.find(doc.select("h1.entry-title").text()) ?: seasonRegex.find(postHtml)
        val globalSeason: Int = sMatch?.let { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toIntOrNull() } ?: 1

        val landingLinks = mutableListOf<Pair<String, String>>()
        content.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            val text = a.text().trim()
            if (href.startsWith("http") && (href.contains("nexdrive") || href.contains("vcloud") || href.contains("vgmlinks") || href.contains("fast-dl") || href.contains("hdvb") || href.contains("watch") || href.contains("fastcloud"))) {
                if (landingLinks.none { it.first == href }) {
                    landingLinks.add(Pair(href, text))
                }
            }
        }

        val detectedEpisodes = mutableSetOf<Int>()

        landingLinks.forEach { (landingUrl, _) ->
            runCatching {
                val resp = client.newCall(GET(landingUrl, headersBuilder().set("Referer", "$baseUrl/").build())).execute()
                val lHtml = resp.body.string()

                val epBlocks = lHtml.split(Regex("""(?=<div[^>]+class=["']ep-title["']|<h[1-6][^>]*>|<p[^>]*>|-:\s*Episodes?:)""", RegexOption.IGNORE_CASE))
                epBlocks.forEach { block ->
                    val epNumMatch = Regex("""(?:Episodes?|Ep)\s*[-:]*\s*(\d+)""", RegexOption.IGNORE_CASE).find(block)
                    if (epNumMatch != null) {
                        val epNum = epNumMatch.groupValues[1].toIntOrNull()
                        if (epNum != null) {
                            detectedEpisodes.add(epNum)
                        }
                    }
                }
            }
        }

        if (detectedEpisodes.isNotEmpty()) {
            val episodes = detectedEpisodes.sorted().map { epNum ->
                val sStr = "S${globalSeason.toString().padStart(2, '0')}"
                val epName = "$sStr Episode ${epNum.toString().padStart(2, '0')}"
                val calculatedNum = epNum.toFloat()
                SEpisode.create().apply {
                    name = epName
                    setUrlWithoutDomain("${anime.url}#ep=$epNum&season=$globalSeason")
                    episode_number = calculatedNum
                    scanlator = audioTag
                }
            }
            return episodes.reversed()
        }

        // Fallback: Check post directly for episode buttons
        val epRegex = Regex("""(?:Episode|Ep|\bE)\s*[-:]?\s*(\d+)""", RegexOption.IGNORE_CASE)
        val postEpisodes = mutableSetOf<Int>()
        content.select("a[href]").forEach { a ->
            val text = a.text().trim()
            val epMatch = epRegex.find(text)
            if (epMatch != null) {
                epMatch.groupValues[1].toIntOrNull()?.let { postEpisodes.add(it) }
            }
        }

        if (postEpisodes.isNotEmpty()) {
            val episodes = postEpisodes.sorted().map { epNum ->
                val sStr = "S${globalSeason.toString().padStart(2, '0')}"
                val epName = "$sStr Episode ${epNum.toString().padStart(2, '0')}"
                val calculatedNum = epNum.toFloat()
                SEpisode.create().apply {
                    name = epName
                    setUrlWithoutDomain("${anime.url}#ep=$epNum&season=$globalSeason")
                    episode_number = calculatedNum
                    scanlator = audioTag
                }
            }
            return episodes.reversed()
        }

        // Single Movie
        return listOf(
            SEpisode.create().apply {
                name = "Full Movie"
                setUrlWithoutDomain(anime.url)
                episode_number = 1f
                scanlator = audioTag
            },
        )
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val rawUrl = if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}"
        val basePostUrl = rawUrl.substringBefore("#")
        val targetEp = Regex("""#ep=(\d+)""", RegexOption.IGNORE_CASE).find(rawUrl)?.groupValues?.get(1)?.toIntOrNull()

        val hosterMap = mutableMapOf<String, MutableList<Pair<String, String>>>()

        runCatching {
            val resp = client.newCall(GET(basePostUrl, headersBuilder().set("Referer", "$baseUrl/").build())).execute()
            val doc = resp.asJsoup()

            val landingLinks = mutableListOf<Pair<String, String>>()
            doc.select("a[href]").forEach { a ->
                val href = a.attr("abs:href")
                val btnText = a.text().trim()
                if (href.startsWith("http") && (href.contains("nexdrive") || href.contains("vcloud") || href.contains("vgmlinks") || href.contains("fast-dl") || href.contains("hdvb") || href.contains("watch") || href.contains("fastcloud"))) {
                    if (landingLinks.none { it.first == href }) {
                        landingLinks.add(Pair(href, btnText))
                    }
                }
            }

            landingLinks.forEach { (landingUrl, btnText) ->
                runCatching {
                    val directServer = getServerName(landingUrl, btnText)
                    if (directServer != null) {
                        val qualityLabel = extractQualityLabel("", btnText)
                        val list = hosterMap.getOrPut(directServer) { mutableListOf() }
                        if (list.none { it.second == landingUrl }) {
                            list.add(Pair(qualityLabel, landingUrl))
                        }
                    }

                    val nexResp = client.newCall(GET(landingUrl, headersBuilder().set("Referer", "$baseUrl/").build())).execute()
                    val nexDoc = nexResp.asJsoup()
                    val lHtml = nexDoc.html()

                    val parseLinks = { bDoc: org.jsoup.nodes.Document ->
                        bDoc.select("a[href]").forEach { na ->
                            val nHref = na.attr("abs:href")
                            val nText = na.text().trim()
                            val serverName = getServerName(nHref, nText)
                            if (serverName != null && nHref.startsWith("http")) {
                                val qualityLabel = extractQualityLabel(nText, btnText)
                                val list = hosterMap.getOrPut(serverName) { mutableListOf() }
                                if (list.none { it.second == nHref }) {
                                    list.add(Pair(qualityLabel, nHref))
                                }
                            }
                        }
                    }

                    if (targetEp != null) {
                        val epBlocks = lHtml.split(Regex("""(?=<div[^>]+class=["']ep-title["']|<h[1-6][^>]*>|<p[^>]*>|-:\s*Episodes?:)""", RegexOption.IGNORE_CASE))
                        epBlocks.forEach { block ->
                            val epMatch = Regex("""(?:Episodes?|Ep)\s*[-:]*\s*(\d+)""", RegexOption.IGNORE_CASE).find(block)
                            if (epMatch != null && epMatch.groupValues[1].toIntOrNull() == targetEp) {
                                val bDoc = Jsoup.parse(block, landingUrl)
                                parseLinks(bDoc)
                            }
                        }
                    } else {
                        parseLinks(nexDoc)
                    }
                }
            }
        }

        if (hosterMap.isEmpty()) {
            return listOf(Hoster(hosterName = "Direct Stream", hosterUrl = "HD|$rawUrl"))
        }

        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return hosterMap.map { (serverName, sources) ->
            Hoster(
                hosterName = serverName,
                hosterUrl = sources.joinToString(";;") { "${it.first}|${it.second}" },
            )
        }.sortedByDescending { isPreferredServer(it.hosterName, prefServer) }
    }

    private fun isPreferredServer(serverName: String, prefServer: String): Boolean {
        if (prefServer.contains("Fast", ignoreCase = true)) {
            return serverName.contains("Fast", ignoreCase = true)
        }
        if (prefServer.contains("HDVB", ignoreCase = true) || prefServer.contains("Watch", ignoreCase = true)) {
            return serverName.contains("HDVB", ignoreCase = true) || serverName.contains("Watch", ignoreCase = true)
        }
        return serverName.contains(prefServer, ignoreCase = true)
    }

    private fun getServerName(href: String, text: String = ""): String? {
        val combined = "$href $text".lowercase()
        return when {
            combined.contains("hdvb") || combined.contains("watch online") || combined.contains("online player") || combined.contains("play online") || combined.contains("/watch") || combined.contains("/stream") || combined.contains("/embed") -> "HDVB Player"
            combined.contains("fast-dl") || combined.contains("fastcloud") || combined.contains("fast download") || combined.contains("fast-cloud") -> "Fast Download"
            combined.contains("vcloud") || combined.contains("v-cloud") || combined.contains("nexdrive") || combined.contains("vgmlinks") -> "V-Cloud"
            combined.contains("dood") -> "DoodStream"
            combined.contains("filemoon") -> "Filemoon"
            combined.contains("streamtape") -> "StreamTape"
            combined.contains("streamwish") || combined.contains("awish") -> "StreamWish"
            else -> null
        }
    }

    private fun extractQualityLabel(btnText: String, landingText: String): String {
        val combined = "$btnText $landingText"
        val qMatch = Regex("""(480p|720p|1080p|2160p|4k|HEVC)""", RegexOption.IGNORE_CASE).find(combined)?.value?.uppercase()
        val sizeMatch = Regex("""\[?([\d.]+\s*(?:MB|GB))\]?""", RegexOption.IGNORE_CASE).find(combined)?.groupValues?.get(1)

        val qual = if (!qMatch.isNullOrBlank()) {
            qMatch
        } else if (!sizeMatch.isNullOrBlank()) {
            val sizeUpper = sizeMatch.uppercase()
            if (sizeUpper.contains("GB")) {
                val sizeNum = Regex("""[\d.]+""").find(sizeMatch)?.value?.toDoubleOrNull() ?: 0.0
                if (sizeNum >= 3.0) "1080P" else "720P"
            } else if (sizeUpper.contains("MB")) {
                val sizeNum = Regex("""[\d.]+""").find(sizeMatch)?.value?.toDoubleOrNull() ?: 0.0
                if (sizeNum >= 700.0) "720P" else "480P"
            } else {
                "HD"
            }
        } else {
            "HD"
        }

        return if (!sizeMatch.isNullOrBlank()) "$qual ($sizeMatch)" else qual
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawHosterUrl = hoster.hosterUrl
        val refHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        val videoList = mutableListOf<Video>()

        val sources = rawHosterUrl.split(";;")
        sources.forEach { sourceStr ->
            val parts = sourceStr.split("|", limit = 2)
            if (parts.size == 2) {
                val qualityLabel = parts[0]
                val url = parts[1]

                runCatching {
                    when {
                        url.contains("hdvb", ignoreCase = true) || url.contains("watch", ignoreCase = true) || url.contains("player", ignoreCase = true) || url.contains("stream", ignoreCase = true) -> {
                            val hdvbResp = runCatching { client.newCall(GET(url, refHeaders)).execute() }.getOrNull()
                            val hdvbDoc = hdvbResp?.asJsoup()
                            val hdvbHtml = hdvbDoc?.html() ?: ""

                            val scriptTexts = hdvbDoc?.select("script")?.map { it.html() } ?: emptyList()
                            val unpackedScripts = scriptTexts.mapNotNull { autoUnpacker(it) }.joinToString("\n")
                            val fullContent = "$hdvbHtml\n$unpackedScripts"

                            var m3u8Url = Regex("""file:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(fullContent)?.groupValues?.get(1)
                                ?: Regex("""src:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(fullContent)?.groupValues?.get(1)
                                ?: Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(fullContent)?.groupValues?.get(1)
                                ?: Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)""", RegexOption.IGNORE_CASE).find(fullContent)?.groupValues?.get(1)

                            if (m3u8Url.isNullOrBlank()) {
                                Regex("""aHR0c[A-Za-z0-9+/=]+""").findAll(fullContent).forEach { m ->
                                    runCatching {
                                        val decoded = String(android.util.Base64.decode(m.value, android.util.Base64.DEFAULT))
                                        if (decoded.contains(".m3u8")) {
                                            m3u8Url = decoded
                                        }
                                    }
                                }
                            }

                            if (m3u8Url.isNullOrBlank()) {
                                val iframeSrc = hdvbDoc?.selectFirst("iframe[src]")?.attr("abs:src")
                                    ?: hdvbDoc?.selectFirst("iframe")?.attr("src")
                                if (!iframeSrc.isNullOrBlank()) {
                                    val embedUrl = if (iframeSrc.startsWith("//")) "https:$iframeSrc" else iframeSrc
                                    val embedResp = runCatching { client.newCall(GET(embedUrl, refHeaders.newBuilder().set("Referer", url).build())).execute() }.getOrNull()
                                    val embedDoc = embedResp?.asJsoup()
                                    val embedHtml = embedDoc?.html() ?: ""
                                    val embedScripts = embedDoc?.select("script")?.map { it.html() } ?: emptyList()
                                    val embedUnpacked = embedScripts.mapNotNull { autoUnpacker(it) }.joinToString("\n")
                                    val embedFull = "$embedHtml\n$embedUnpacked"

                                    m3u8Url = Regex("""file:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(embedFull)?.groupValues?.get(1)
                                        ?: Regex("""src:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(embedFull)?.groupValues?.get(1)
                                        ?: Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(embedFull)?.groupValues?.get(1)
                                        ?: Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)""", RegexOption.IGNORE_CASE).find(embedFull)?.groupValues?.get(1)

                                    if (m3u8Url.isNullOrBlank()) {
                                        Regex("""aHR0c[A-Za-z0-9+/=]+""").findAll(embedFull).forEach { m ->
                                            runCatching {
                                                val decoded = String(android.util.Base64.decode(m.value, android.util.Base64.DEFAULT))
                                                if (decoded.contains(".m3u8")) {
                                                    m3u8Url = decoded
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (!m3u8Url.isNullOrBlank()) {
                                var finalM3u8 = m3u8Url!!
                                if (finalM3u8.startsWith("//")) {
                                    finalM3u8 = "https:$finalM3u8"
                                } else if (finalM3u8.startsWith("/")) {
                                    val domainUrl = url.substringBefore("/watch").substringBefore("/embed").trimEnd('/')
                                    finalM3u8 = "$domainUrl$finalM3u8"
                                }
                                videoList.addAll(
                                    playlistUtils.extractFromHls(
                                        finalM3u8,
                                        referer = url,
                                        masterHeaders = refHeaders,
                                        videoHeaders = refHeaders,
                                        videoNameGen = { q -> "HDVB Player - $q ($qualityLabel)" },
                                    ),
                                )
                            } else {
                                videoList.add(
                                    Video(
                                        videoUrl = url,
                                        videoTitle = "HDVB Player - $qualityLabel",
                                        headers = refHeaders,
                                    ),
                                )
                            }
                        }

                        url.contains("dood", ignoreCase = true) ->
                            doodExtractor.videosFromUrl(url).map { v ->
                                Video(videoUrl = v.videoUrl, videoTitle = "$qualityLabel - ${v.videoTitle}", headers = v.headers, subtitleTracks = v.subtitleTracks)
                            }.let { videoList.addAll(it) }

                        url.contains("filemoon", ignoreCase = true) ->
                            filemoonExtractor.videosFromUrl(url, prefix = "$qualityLabel - ", headers = refHeaders).let { videoList.addAll(it) }

                        url.contains("streamtape", ignoreCase = true) ->
                            streamtapeExtractor.videoFromUrl(url, quality = "$qualityLabel - StreamTape")?.let { videoList.add(it) }

                        url.contains("streamwish", ignoreCase = true) || url.contains("awish", ignoreCase = true) ->
                            streamwishExtractor.videosFromUrl(url, prefix = "$qualityLabel - ").let { videoList.addAll(it) }

                        url.contains("fast-dl", ignoreCase = true) || url.contains("fastcloud", ignoreCase = true) -> {
                            val pageResp = runCatching { client.newCall(GET(url, refHeaders)).execute() }.getOrNull()
                            val pageDoc = pageResp?.asJsoup()
                            val btnHref = pageDoc?.selectFirst("a#download-button, a.download, a[href*='dl.php']")?.attr("href")
                            if (!btnHref.isNullOrBlank()) {
                                val dlUrl = if (btnHref.startsWith("http")) {
                                    btnHref
                                } else {
                                    val baseDl = url.substringBeforeLast('/')
                                    "$baseDl/${btnHref.removePrefix("/")}"
                                }
                                val prepUrl = if (dlUrl.contains("?")) "$dlUrl&prepare=1&auto=1" else "$dlUrl?prepare=1&auto=1"
                                val prepHeaders = refHeaders.newBuilder()
                                    .set("Referer", url)
                                    .set("X-Requested-With", "XMLHttpRequest")
                                    .build()
                                val jsonResp = runCatching { client.newCall(GET(prepUrl, prepHeaders)).execute().body.string() }.getOrNull()
                                val directUrl = jsonResp?.let { Regex(""""url"\s*:\s*"([^"]+)"""").find(it)?.groupValues?.get(1)?.replace("\\/", "/") }
                                val streamUrl = directUrl?.takeIf { it.isNotBlank() } ?: dlUrl
                                videoList.add(
                                    Video(
                                        videoUrl = streamUrl,
                                        videoTitle = "$qualityLabel - Fast Download",
                                        headers = refHeaders,
                                    ),
                                )
                            }
                        }

                        else -> {
                            val postReq = Request.Builder()
                                .url(url)
                                .post(FormBody.Builder().build())
                                .headers(refHeaders)
                                .build()
                            val postResp = runCatching { client.newCall(postReq).execute() }.getOrNull()
                            val doc = postResp?.asJsoup() ?: client.newCall(GET(url, refHeaders)).execute().asJsoup()

                            val vdLink = doc.selectFirst("a#download-button, a.download, a#vd, a[cf-cache], a[href*='/file/'], a.btn-success, a.download-btn, div.vd a[href]")?.attr("abs:href")
                            val finalStreamUrl = if (!vdLink.isNullOrBlank()) vdLink else url

                            if (finalStreamUrl.contains(".m3u8")) {
                                videoList.addAll(
                                    playlistUtils.extractFromHls(
                                        finalStreamUrl,
                                        referer = url,
                                        masterHeaders = refHeaders,
                                        videoHeaders = refHeaders,
                                        videoNameGen = { q -> "$qualityLabel - $q" },
                                    ),
                                )
                            } else {
                                videoList.add(
                                    Video(
                                        videoUrl = finalStreamUrl,
                                        videoTitle = qualityLabel,
                                        headers = refHeaders,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        val qualityOrder = listOf("2160P", "1080P", "720P", "480P", "HD")
        return videoList.sortedWith(
            compareBy { video ->
                val index = qualityOrder.indexOfFirst { video.videoTitle.contains(it, ignoreCase = true) }
                if (index == -1) qualityOrder.size else index
            },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedWith(
            compareByDescending<Video> { isPreferredServer(it.videoTitle, prefServer) }
                .thenByDescending { it.videoTitle.contains(prefQuality, ignoreCase = true) },
        )
    }

    // ============================ Recommendations ========================
    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val doc = client.newCall(GET("$baseUrl${anime.url}", headers)).execute().asJsoup()
        val items = doc.select("article.post-item, div.recent-posts li").mapNotNull { element ->
            val linkEl = element.selectFirst("a") ?: return@mapNotNull null
            val href = linkEl.attr("href")
            if (href.isBlank() || href.contains("#")) return@mapNotNull null
            SAnime.create().apply {
                title = linkEl.attr("title").ifEmpty { linkEl.text() }.trim()
                setUrlWithoutDomain(href)
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
            }
        }
        return if (items.isNotEmpty()) listOf(Related("Related", items)) else emptyList()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p"),
            entryValues = listOf("1080p", "720p", "480p"),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = listOf("Fast Download", "HDVB Player", "V-Cloud", "Filemoon", "StreamWish", "DoodStream", "StreamTape"),
            entryValues = listOf("Fast Download", "HDVB Player", "V-Cloud", "Filemoon", "StreamWish", "DoodStream", "StreamTape"),
        )
    }

    companion object {
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Fast Download"
    }
}
