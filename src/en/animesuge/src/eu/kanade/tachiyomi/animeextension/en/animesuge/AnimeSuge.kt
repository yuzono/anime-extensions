package eu.kanade.tachiyomi.animeextension.en.animesuge

import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.BuildConfig
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.anikototheme.AnikotoTheme
import eu.kanade.tachiyomi.multisrc.anikototheme.EpisodeListResponse
import eu.kanade.tachiyomi.multisrc.anikototheme.EpisodeMeta
import eu.kanade.tachiyomi.multisrc.anikototheme.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.multisrc.anikototheme.GenreFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.LanguageFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.RatingFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.SeasonFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.SortFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.SourceFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.StatusFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.TypeFilter
import eu.kanade.tachiyomi.multisrc.anikototheme.YearFilter
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.net.URLEncoder

class AnimeSuge : AnikotoTheme() {

    override val name = "AnimeSuge"
    override val defaultBaseUrl = "https://animesuge.cz"
    override val lang = "en"

    override val popularAnimeSelector = "div.main-card > div.item, div.items > div.item, div.item"

    private val myMetadataFetcher by lazy { EpisodeMetadataFetcher(client, json, null, BuildConfig.TMDB_API) }

    private val loadThumbnails: Boolean
        get() = preferences.getBoolean("pref_load_thumbnails", true)

    private val loadTitles: Boolean
        get() = preferences.getBoolean("pref_load_titles", true)

    private val loadDescriptions: Boolean
        get() = preferences.getBoolean("pref_load_descriptions", true)

    companion object {
        private val epRegex = Regex("/ep-\\d+$")
        private val mangaIdRegex = Regex("""mangaId\s*=\s*(\d+)""")
        private val bgImageRegex = Regex("""url\(['"]?([^'")]+)['"]?\)""")
    }

    // ── VRF Helpers ──────────────────────────────────────────────────────────

    private fun rc4(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        var i = 0
        j = 0
        val out = ByteArray(input.size)
        for (x in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            out[x] = ((input[x].toInt() and 0xFF) xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
        return out
    }

    private fun shiftCharcode(t: String): ByteArray {
        val result = ByteArray(t.length)
        for (r in t.indices) {
            var s = t[r].code
            when (r % 8) {
                0 -> s -= 3
                1 -> s += 3
                2 -> s -= 4
                3 -> s += 2
                4 -> s -= 2
                5 -> s += 5
                6 -> s += 4
                7 -> s += 5
            }
            result[r] = s.toByte()
        }
        return result
    }

    private fun rot13(s: String) = s.map { c ->
        when (c) {
            in 'a'..'z' -> ((c.code - 'a'.code + 13) % 26 + 'a'.code).toChar()
            in 'A'..'Z' -> ((c.code - 'A'.code + 13) % 26 + 'A'.code).toChar()
            else -> c
        }
    }.joinToString("")

    override fun getVrf(animeId: String): String {
        val encoded = URLEncoder.encode(animeId, "UTF-8").replace("+", "%20")
        val key = "ysJhV6U27FVIjjuk".toByteArray(Charsets.UTF_8)
        val rc4Bytes = rc4(key, encoded.toByteArray(Charsets.UTF_8))
        val b64 = Base64.encodeToString(rc4Bytes, Base64.URL_SAFE or Base64.NO_WRAP)
        val shifted = shiftCharcode(b64)
        val b64Shifted = Base64.encodeToString(shifted, Base64.URL_SAFE or Base64.NO_WRAP)
        return rot13(b64Shifted)
    }

    // ── Search & Browse Overrides ────────────────────────────────────────────

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val response = client.newCall(GET("$baseUrl/most-viewed?page=$page")).execute()
        return parseAnimePage(response.asJsoup())
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val response = client.newCall(GET("$baseUrl/latest-updated?page=$page")).execute()
        return parseAnimePage(response.asJsoup())
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val urlBuilder = "$baseUrl/filter".toHttpUrl().newBuilder()
        if (query.isNotBlank()) urlBuilder.addQueryParameter("keyword", query)
        for (filter in filters) {
            when (filter) {
                is SortFilter -> filter.toQuery()?.let { urlBuilder.addQueryParameter("sort", it) }
                is GenreFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("genre[]", it) }
                is TypeFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("term_type[]", it) }
                is StatusFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("status[]", it) }
                is LanguageFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("language[]", it) }
                is SeasonFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("season[]", it) }
                is YearFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("year[]", it) }
                is RatingFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("rating[]", it) }
                is SourceFilter -> filter.toQueries().forEach { urlBuilder.addQueryParameter("source[]", it) }
                else -> {}
            }
        }
        urlBuilder.addQueryParameter("page", page.toString())
        val response = client.newCall(GET(urlBuilder.build().toString())).execute()
        return parseAnimePage(response.asJsoup())
    }

    private fun parseAnimePage(doc: org.jsoup.nodes.Document): AnimesPage {
        val elements = doc.select(popularAnimeSelector)
        val animes = elements.mapNotNull { el ->
            val linkEl = el.selectFirst("div.name a") ?: el.selectFirst("a.poster") ?: return@mapNotNull null
            var href = linkEl.attr("href")
            if (href.startsWith("http")) {
                href = href.substringAfter(baseUrl)
            }
            val slug = href.replace(epRegex, "").trimStart('/')
            val titleText = linkEl.text().trim().ifEmpty { el.selectFirst("img")?.attr("alt")?.trim() ?: "Unknown" }
            val thumb = el.selectFirst("img")?.absUrl("data-src")?.ifEmpty { null }
                ?: el.selectFirst("img")?.absUrl("src")
            SAnime.create().apply {
                url = slug
                title = titleText
                thumbnail_url = thumb
            }
        }.distinctBy { it.url }
        val hasNext = doc.select("a[rel=next], li.page-item.next:not(.disabled)").isNotEmpty()
        return AnimesPage(animes, hasNext)
    }

    // ── Details & Episodes Overrides ─────────────────────────────────────────

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val path = if (anime.url.startsWith("/")) anime.url else "/${anime.url}"
        val response = client.newCall(GET(baseUrl + path)).execute()
        val doc = response.asJsoup()

        val titleText = doc.selectFirst("h1.title")?.text()?.trim() ?: anime.title
        val thumbnail = doc.selectFirst("#media-info .poster img")?.absUrl("src")

        val descFull = doc.selectFirst(".description .full div")?.text()?.trim()
        val descShort = doc.selectFirst(".description .short div")?.text()?.trim()
        val synopsis = descFull ?: descShort ?: ""

        val metaMap = mutableMapOf<String, String>()
        doc.select(".meta > div").forEach { el ->
            val label = el.selectFirst("div")?.text()?.removeSuffix(":")?.trim() ?: ""
            val value = el.selectFirst("span")?.text()?.trim() ?: ""
            if (label.isNotEmpty() && value.isNotEmpty()) {
                metaMap[label] = value
            }
        }

        val genresText = doc.select(".meta div:contains(Genre) span a").eachText().joinToString(", ")
        val studiosText = doc.select(".meta div:contains(Studios) span a").eachText().joinToString(", ")
        val statusText = metaMap["Status"] ?: ""

        val desc = buildString {
            if (synopsis.isNotEmpty()) append(synopsis)
            metaMap["MAL"]?.takeIf { it.isNotBlank() }?.let { append("\n\nMAL Score: $it") }
            metaMap["Type"]?.takeIf { it.isNotBlank() }?.let { append("\nType: $it") }
            metaMap["Premiered"]?.takeIf { it.isNotBlank() }?.let { append("\nPremiered: $it") }
            metaMap["Aired"]?.takeIf { it.isNotBlank() }?.let { append("\nAired: $it") }
            metaMap["Duration"]?.takeIf { it.isNotBlank() }?.let { append("\nDuration: $it") }
            if (studiosText.isNotBlank()) append("\nStudio: $studiosText")
        }

        val animeStatus = when {
            statusText.contains("Currently Airing", ignoreCase = true) -> SAnime.ONGOING
            statusText.contains("Finished Airing", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        return SAnime.create().apply {
            url = anime.url
            title = titleText
            thumbnail_url = thumbnail
            description = desc
            genre = genresText
            status = animeStatus
            author = if (studiosText.isNotBlank()) studiosText else null
            artist = author
            initialized = true
        }
    }

    override fun relatedAnimeListRequest(anime: SAnime): Request {
        val path = if (anime.url.startsWith("/")) anime.url else "/${anime.url}"
        return GET(baseUrl + path, headers)
    }

    override fun relatedAnimeListParse(response: Response): List<SAnime> {
        val doc = response.asJsoup()
        val seen = mutableSetOf(response.request.url.encodedPath.trimStart('/'))
        val related = mutableListOf<SAnime>()

        val animeId = doc.selectFirst(".favourite[data-id], [data-id]")?.attr("data-id")
            ?: mangaIdRegex.find(doc.html())?.groupValues?.get(1)
        if (!animeId.isNullOrBlank() && doc.selectFirst("#ani-seasons") != null) {
            runCatching {
                val ajaxHeaders = headersBuilder()
                    .set("X-Requested-With", "XMLHttpRequest")
                    .set("Referer", response.request.url.toString())
                    .build()
                client.newCall(GET("$baseUrl/api/seasons/$animeId", ajaxHeaders)).execute().use { res ->
                    val seasonsJson = json.decodeFromString<EpisodeListResponse>(res.body.string())
                    if (seasonsJson.result.isNotBlank()) {
                        Jsoup.parse(seasonsJson.result).select("a.swiper-slide:not(.active)").forEach { el ->
                            val slug = el.attr("href")
                                .substringAfter(baseUrl)
                                .replace(epRegex, "")
                                .trimStart('/')
                            val titleText = el.selectFirst("span")?.text()?.trim().orEmpty()
                            if (slug.isNotBlank() && titleText.isNotBlank() && seen.add(slug)) {
                                val style = el.selectFirst(".swiper-banner")?.attr("style").orEmpty()
                                val thumb = bgImageRegex.find(style)?.groupValues?.get(1)
                                related.add(
                                    SAnime.create().apply {
                                        url = slug
                                        title = titleText
                                        thumbnail_url = thumb
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        doc.select("div.anime.mini-card a.item").forEach { el ->
            val slug = el.attr("href")
                .substringAfter(baseUrl)
                .replace(epRegex, "")
                .trimStart('/')
            val titleText = el.selectFirst("p.name")?.text()?.trim()
                ?: el.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            if (slug.isNotBlank() && titleText.isNotBlank() && seen.add(slug)) {
                val thumb = el.selectFirst("img")?.absUrl("data-src")?.ifEmpty { null }
                    ?: el.selectFirst("img")?.absUrl("src")
                related.add(
                    SAnime.create().apply {
                        url = slug
                        title = titleText
                        thumbnail_url = thumb
                    },
                )
            }
        }

        return related
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val slug = anime.url
        val path = if (slug.startsWith("/")) slug else "/$slug"
        val detailResponse = client.newCall(GET(baseUrl + path)).execute()
        val detailDoc = detailResponse.asJsoup()

        val animeId = detailDoc.selectFirst(".favourite[data-id], [data-id]")?.attr("data-id")
            ?: mangaIdRegex.find(detailDoc.html())?.groupValues?.get(1)
            ?: return emptyList()

        val vrf = getVrf(animeId)
        val ajaxUrl = "$baseUrl/ajax/episode/list/$animeId?vrf=$vrf"
        val headers = headersBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", "$baseUrl/")
            .build()
        val ajaxResponse = client.newCall(GET(ajaxUrl, headers)).execute()
        val ajaxJson = json.decodeFromString<EpisodeListResponse>(ajaxResponse.body.string())
        if (ajaxJson.result.isEmpty()) {
            return emptyList()
        }

        val epDoc = Jsoup.parse(ajaxJson.result)
        val elements = epDoc.select("a[data-ids]")
        val episodes = elements.mapNotNull { element ->
            val slugNum = element.attr("data-slug")
            val num = element.text().trim().ifEmpty { slugNum }.toIntOrNull() ?: slugNum.toIntOrNull() ?: 1
            val malId = element.attr("data-mal")
            val timestamp = element.attr("data-timestamp")
            val dataIds = element.attr("data-ids")
            val hasSub = element.attr("data-sub") == "1"
            val hasDub = element.attr("data-dub") == "1"
            var title = element.attr("title").trim()
            if (title.isBlank()) {
                title = element.attr("data-num").trim()
            }
            if (title.isBlank()) {
                title = "Episode $num"
            }

            val meta = EpisodeMeta(slug, num.toString(), malId, timestamp, dataIds, hasSub, hasDub, title)
            SEpisode.create().apply {
                // Encode the full EpisodeMeta in the URL fragment so getHosterList can
                // discover servers without a refetch (same contract as the theme).
                url = meta.encode()
                name = title
                episode_number = num.toFloat()
                date_upload = (timestamp.toLongOrNull() ?: 0L) * 1000L
                fillermark = element.hasClass("filler")
                val scanlatorList = mutableListOf<String>()
                if (hasSub) scanlatorList.add("Sub")
                if (hasDub) scanlatorList.add("Dub")
                scanlator = if (scanlatorList.isEmpty()) "Raw" else scanlatorList.joinToString(" / ")
            }
        }.reversed()

        val malId = elements.firstNotNullOfOrNull { it.attr("data-mal").takeIf { mal -> mal.isNotEmpty() } } ?: ""
        return enrichEpisodesWithMetadata(episodes, detailDoc, malId)
    }

    private suspend fun enrichEpisodesWithMetadata(
        episodes: List<SEpisode>,
        detailDoc: org.jsoup.nodes.Document,
        malId: String,
    ): List<SEpisode> {
        val showThumbs = loadThumbnails
        val showTitles = loadTitles
        val showDescs = loadDescriptions
        if (!showThumbs && !showTitles && !showDescs) return episodes

        val animeTitle = detailDoc.selectFirst("h1.title")?.text()?.trim() ?: ""
        if (malId.isBlank() && animeTitle.isBlank()) return episodes

        val animeCoverUrl = detailDoc.selectFirst("#media-info .poster img")?.absUrl("src")

        return try {
            val metadataMap = myMetadataFetcher.fetch(malId, animeTitle, animeCoverUrl)
            if (metadataMap.isEmpty()) {
                return episodes
            }

            episodes.map { episode ->
                val epNum = episode.episode_number.toInt()
                val episodeMeta = metadataMap[epNum] ?: return@map episode
                episode.apply {
                    if (showThumbs && !episodeMeta.thumbnailUrl.isNullOrEmpty()) {
                        preview_url = episodeMeta.thumbnailUrl
                    }
                    if (showDescs && !episodeMeta.description.isNullOrEmpty()) {
                        summary = episodeMeta.description
                    }
                    if (showTitles && !episodeMeta.title.isNullOrBlank()) {
                        val epNumStr = if (episode_number % 1 == 0f) episode_number.toInt().toString() else episode_number.toString()
                        name = "Episode $epNumStr: ${episodeMeta.title}"
                    }
                }
            }
        } catch (e: Exception) {
            episodes
        }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val path = EpisodeMeta.extractUrlPath(episode.url)
        return baseUrl + path.replace("/watch/anime/", "/anime/").replace("/watch/", "/anime/")
    }

    override suspend fun fetchFreshEpisodeMeta(slug: String, epNum: String): EpisodeMeta? {
        try {
            // Suge stores plain slugs in EpisodeMeta (getCleanSlug strips /watch/ + /anime/),
            // so probe the canonical detail paths in order.
            val cleanSlug = getCleanSlug(slug)
            val detailDoc = listOf(
                "$baseUrl/anime/$cleanSlug",
                "$baseUrl/anime/$cleanSlug/ep-1",
                "$baseUrl/watch/$cleanSlug/ep-$epNum",
            ).firstNotNullOfOrNull { url ->
                runCatching {
                    val doc = client.newCall(GET(url)).execute().asJsoup()
                    val hasId = doc.selectFirst(".favourite[data-id], [data-id]") != null ||
                        mangaIdRegex.containsMatchIn(doc.html())
                    if (hasId) doc else null
                }.getOrNull()
            } ?: return null
            val animeId = detailDoc.selectFirst(".favourite[data-id], [data-id]")?.attr("data-id")
                ?: mangaIdRegex.find(detailDoc.html())?.groupValues?.get(1)
                ?: return null

            val vrf = getVrf(animeId)
            val ajaxUrl = "$baseUrl/ajax/episode/list/$animeId?vrf=$vrf"
            val headers = headersBuilder()
                .set("X-Requested-With", "XMLHttpRequest")
                .set("Referer", "$baseUrl/")
                .build()
            val ajaxResponse = client.newCall(GET(ajaxUrl, headers)).execute()
            val ajaxJson = json.decodeFromString<EpisodeListResponse>(ajaxResponse.body.string())
            if (ajaxJson.result.isEmpty()) return null

            val epDoc = Jsoup.parse(ajaxJson.result)
            val elements = epDoc.select("a[data-ids]")
            for (element in elements) {
                val slugNum = element.attr("data-slug")
                val num = element.text().trim().ifEmpty { slugNum }.toIntOrNull() ?: slugNum.toIntOrNull() ?: 1
                if (num.toString() == epNum || slugNum == epNum) {
                    val malId = element.attr("data-mal")
                    val timestamp = element.attr("data-timestamp")
                    val dataIds = element.attr("data-ids")
                    val hasSub = element.attr("data-sub") == "1"
                    val hasDub = element.attr("data-dub") == "1"
                    var title = element.attr("title").trim()
                    if (title.isBlank()) {
                        title = element.attr("data-num").trim()
                    }
                    if (title.isBlank()) {
                        title = "Episode $num"
                    }
                    return EpisodeMeta(cleanSlug, epNum, malId, timestamp, dataIds, hasSub, hasDub, title)
                }
            }
        } catch (e: Exception) {
            loge("fetchFreshEpisodeMeta FAILED", e)
        }
        return null
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // The shared theme screen covers playback, servers, episode metadata, smart search and
        // details; the old exclude/title-language rows here were never read by the source.
        super.setupPreferenceScreen(screen)
    }
}
