package eu.kanade.tachiyomi.animeextension.all.javguru

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.javcoverfetcher.JavCoverFetcher
import aniyomi.lib.javcoverfetcher.JavCoverFetcher.fetchHDCovers
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.all.javguru.extractors.EmTurboExtractor
import eu.kanade.tachiyomi.animeextension.all.javguru.extractors.MaxStreamExtractor
import eu.kanade.tachiyomi.animeextension.all.javguru.extractors.VidaraExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMapNotNullBlocking
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.select.Elements
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.min

@Source
abstract class JavGuru :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = true

    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        .set("Accept-Language", "en-GB,en-US;q=0.9,en;q=0.8")

    private val noRedirectClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .build()
    }

    private val preferences by getPreferencesLazy()

    @Volatile
    private lateinit var popularElements: Elements

    // ========================= Popular =========================

    override suspend fun getPopularAnime(page: Int): AnimesPage = if (page == 1) {
        client.newCall(popularRequest(page))
            .awaitSuccess()
            .use(::popularParse)
    } else {
        cachedPopularAnimeParse(page)
    }

    private fun popularRequest(page: Int) = GET("$baseUrl/most-watched-rank/", headers)

    private fun popularParse(response: Response): AnimesPage {
        popularElements = response.useAsJsoup().select(".rank-item")

        return cachedPopularAnimeParse(1)
    }

    private fun cachedPopularAnimeParse(page: Int): AnimesPage {
        val end = min(page * 20, popularElements.size)
        val entries = popularElements.subList((page - 1) * 20, end).map { element ->
            SAnime.create().apply {
                element.select(".rank-title a").let { a ->
                    getIDFromUrl(a)?.let { url = it }
                        ?: setUrlWithoutDomain(a.attr("href"))

                    title = a.text()
                }
                thumbnail_url = element.select("img").attr("abs:src")
            }
        }
        return AnimesPage(entries, end < popularElements.size)
    }

    // ========================= Latest =========================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val url = baseUrl + if (page > 1) "/page/$page/" else ""

        return GET(url, headers)
    }

    private fun latestParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()

        val entries = document.select("div.site-content div.inside-article:not(:contains(nothing))").map { element ->
            SAnime.create().apply {
                element.select("a").let { a ->
                    getIDFromUrl(a)?.let { url = it }
                        ?: setUrlWithoutDomain(a.attr("href"))
                }
                thumbnail_url = element.select("img").attr("abs:src")
                title = element.select("h2 > a").text()
            }
        }

        val page = document.location()
            .pageNumberFromUrlOrNull() ?: 1

        val lastPage = document.select("div.wp-pagenavi a")
            .last()
            ?.attr("href")
            .pageNumberFromUrlOrNull() ?: 1

        return AnimesPage(entries, page < lastPage)
    }

    // ========================= Search =========================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl?.host == baseUrl.toHttpUrl().host) {
            val cleanSegments = queryUrl.pathSegments.filter { it.isNotEmpty() }
            if (cleanSegments.size == 1) {
                val idOrSlug = cleanSegments[0]
                val url = "/$idOrSlug/"
                val tempAnime = SAnime.create().apply { this.url = url }
                return getAnimeDetails(tempAnime).let {
                    val anime = it.apply { this.url = url }
                    AnimesPage(listOf(anime), false)
                }
            }
        }

        if (query.startsWith(PREFIX_ID)) {
            val id = query.substringAfter(PREFIX_ID)
            if (id.toIntOrNull() == null) {
                return AnimesPage(emptyList(), false)
            }
            val url = "/$id/"
            val tempAnime = SAnime.create().apply { this.url = url }
            return getAnimeDetails(tempAnime).let {
                val anime = it.apply { this.url = url }
                AnimesPage(listOf(anime), false)
            }
        }

        if (query.isNotEmpty()) {
            return client.newCall(searchRequest(page, query, filters))
                .awaitSuccess()
                .use(::searchParse)
        } else {
            val selectedTags = filters.filterIsInstance<TagGroup>().firstOrNull()?.state?.filter { it.state } ?: emptyList()
            if (selectedTags.isNotEmpty()) {
                val combinedSlug = selectedTags.joinToString("+") { it.urlPart.trim('/').substringAfterLast('/') }
                val url = "$baseUrl/tag/$combinedSlug/" + if (page > 1) "page/$page/" else ""
                val request = GET(url, headers)
                return client.newCall(request)
                    .awaitSuccess()
                    .use(::searchParse)
            }

            filters.forEach { filter ->
                when (filter) {
                    is CategoryFilter -> {
                        if (filter.state != 0) {
                            val url = "$baseUrl${filter.toUrlPart()}" + if (page > 1) "page/$page/" else ""
                            val request = GET(url, headers)
                            return client.newCall(request)
                                .awaitSuccess()
                                .use(::searchParse)
                        }
                    }

                    is ActressFilter,
                    is ActorFilter,
                    is StudioFilter,
                    is MakerFilter,
                    -> {
                        if (filter.state.isNotEmpty()) {
                            val url = "$baseUrl${filter.toUrlPart()}" + if (page > 1) "page/$page/" else ""
                            val request = GET(url, headers)
                            return client.newCall(request)
                                .awaitIgnoreCode(404)
                                .use(::searchParse)
                        }
                    }

                    else -> { }
                }
            }
        }

        throw Exception("Select at least one Filter")
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            addQueryParameter("s", query)
        }.build().toString()

        return GET(url, headers)
    }

    private fun searchParse(response: Response) = latestParse(response)

    // ========================= Details =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.newCall(GET(getAnimeUrl(anime), headers)).awaitSuccess().use(::detailsParse).apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            client.newCall(GET(getAnimeUrl(anime), headers)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        },
    )

    private fun detailsParse(response: Response): SAnime {
        val document = response.useAsJsoup()

        val javId = document.selectFirst(".infoleft li:contains(code)")?.ownText()
        val siteCover = document.select(".large-screenshot img").attr("abs:src")

        return SAnime.create().apply {
            title = document.select(".titl").text()
            genre = document.select(".infoleft a[rel*=tag]").joinToString { it.text() }
            author = document.selectFirst(".infoleft li:contains(studio) a")?.text()
            artist = document.selectFirst(".infoleft li:contains(label) a")?.text()
            status = SAnime.COMPLETED
            description = buildString {
                document.selectFirst(".infoleft li:contains(code)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(director)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(studio)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(label)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(actor)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(actress)")?.text()?.let { append("$it\n") }
                document.selectFirst(".infoleft li:contains(release date)")?.text()?.let { append("$it\n") }
            }
            thumbnail_url = if (preferences.fetchHDCovers) {
                javId?.let { JavCoverFetcher.getCoverById(it) } ?: siteCover
            } else {
                siteCover
            }
        }
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = client.newCall(GET(getAnimeUrl(anime), headers)).awaitSuccess().use { response ->
        listOf(Related("Related", relatedParse(response)))
    }

    private fun relatedParse(response: Response): List<SAnime> {
        val document = response.useAsJsoup()
        return document.select("div.woo-sc-related-posts li").map { element ->
            SAnime.create().apply {
                element.select("a.thumbnail").let { a ->
                    getIDFromUrl(a)?.let { url = it }
                        ?: setUrlWithoutDomain(a.attr("href"))
                }
                element.select("img").let {
                    title = it.attr("alt").ifBlank {
                        element.select("a.related-title").attr("title")
                    }
                    thumbnail_url = it.attr("abs:src")
                }
            }
        }
    }

    // ========================= Episodes =========================

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val dateText = document.selectFirst("span.thedate")?.text()?.substringAfter("Posted:")?.trim()
        val dateUpload = DATE_FORMATTER.tryParse(dateText)

        return listOf(
            SEpisode.create().apply {
                url = response.request.url.encodedPath
                name = "Episode"
                date_upload = dateUpload
            },
        )
    }

    // ========================= Videos =========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(getEpisodeUrl(episode), headers)).awaitSuccess().use(::hostersParse)

    private fun hostersParse(response: Response): List<Hoster> {
        val document = response.useAsJsoup()

        val iframeData = document.selectFirst("script:containsData(iframe_url)")?.html()
            ?: return emptyList()

        val iframeUrls = IFRAME_B64_REGEX.findAll(iframeData)
            .map { it.groupValues[1] }
            .map { String(Base64.decode(it, Base64.DEFAULT)) }
            .toList()

        return iframeUrls
            .parallelMapNotNullBlocking(::resolveHosterUrl)
    }

    private suspend fun resolveHosterUrl(iframeUrl: String): Hoster? = runCatching {
        val httpUrl = iframeUrl.toHttpUrlOrNull()
        val queryParam = httpUrl?.queryParameterNames?.firstOrNull { it.endsWith("d") && it.length == 2 }
        val token = queryParam?.let { httpUrl.queryParameter(it) }?.takeIf { it.isNotEmpty() }
        val finalUrl = if (httpUrl != null && queryParam != null && token != null) {
            val rtype = "${queryParam[0]}r"
            httpUrl.newBuilder()
                .removeAllQueryParameters(queryParam)
                .addQueryParameter(rtype, token.reversed())
                .build()
                .toString()
        } else {
            val iframeDocument = client.newCall(GET(iframeUrl, headers))
                .awaitSuccess().useAsJsoup()
            val script = iframeDocument.selectFirst("script:containsData(cfg)")?.html() ?: return null
            val cid = CID_REGEX.find(script)?.groupValues?.get(1) ?: return null
            val rawBase = BASE_REGEX.find(script)?.groupValues?.get(1) ?: return null
            val base = iframeUrl.toHttpUrlOrNull()?.resolve(rawBase)?.toString() ?: rawBase
            val rtype = RTYPE_REGEX.find(script)?.groupValues?.get(1) ?: "x"
            val keys = KEYS_REGEX.find(script)?.groupValues?.get(1)
                ?.split(",")
                ?.map { it.trim().removeSurrounding("'").removeSurrounding("\"") }
                ?: return null

            val element = iframeDocument.getElementById(cid) ?: return null
            val tokenBuilder = StringBuilder()
            for (key in keys) {
                tokenBuilder.append(element.attr(key))
            }
            val fullToken = tokenBuilder.toString()
            if (fullToken.isBlank()) return null
            base.toHttpUrlOrNull()
                ?.newBuilder()
                ?.addQueryParameter("${rtype}r", fullToken.reversed())
                ?.build()
                ?.toString()
                ?: "$base?${rtype}r=${fullToken.reversed()}"
        }

        val newHeaders = headersBuilder()
            .set("Referer", iframeUrl)
            .build()

        val redirectUrl = noRedirectClient.newCall(GET(finalUrl, newHeaders))
            .await().use { it.header("location") }
            ?: return null

        val host = redirectUrl.toHttpUrlOrNull()?.host ?: return null

        return Hoster(
            hosterUrl = redirectUrl,
            hosterName = host,
        )
    }.getOrNull()

    private val streamWishExtractor by lazy {
        val swHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        StreamWishExtractor(client, swHeaders)
    }
    private val vidHideExtractor by lazy {
        val jcHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()
        VidHideExtractor(client, jcHeaders)
    }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val maxStreamExtractor by lazy { MaxStreamExtractor(client, headers) }
    private val emTurboExtractor by lazy { EmTurboExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val hosterUrl = hoster.hosterUrl
        val host = hosterUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return emptyList()

        return when {
            listOf("javplaya", "javclan", "streamhg").any { host.contains(it) } -> {
                val label = if (host.contains("streamhg")) "StreamHG" else "JavClan"
                val videos = runCatching {
                    vidHideExtractor.videosFromUrl(hosterUrl) { quality ->
                        "$label - $quality"
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                    // The embed host's own /stream/ playlists list segments on TikTok's image CDN, which the player can't decode
                    .filterNot { video ->
                        video.videoUrl.toHttpUrlOrNull()?.let { it.host == host && it.pathSegments.firstOrNull() == "stream" } == true
                    }

                videos.ifEmpty {
                    streamWishExtractor.videosFromUrl(hosterUrl) { quality ->
                        "$label - $quality"
                    }.map { video ->
                        val newHeaders = (video.headers ?: headers).newBuilder()
                            .set("Referer", "$baseUrl/")
                            .set("Origin", baseUrl)
                            .build()
                        video.copy(
                            headers = newHeaders,
                        )
                    }
                }
            }

            host.contains("javlesbians") -> {
                voeExtractor.videosFromUrl(hosterUrl, "JavLesbians")
            }

            listOf("streamhihi", "lulustream").any { host.contains(it) } -> {
                luluExtractor.videosFromUrl(hosterUrl, "")
            }

            host.contains("vidara") -> {
                vidaraExtractor.videosFromUrl(hosterUrl)
            }

            host.contains("streamtape") -> {
                streamTapeExtractor.videoFromUrl(hosterUrl).let(::listOfNotNull)
            }

            listOf("dood", "ds2play", "vide0").any { host.contains(it) } -> {
                doodExtractor.videosFromUrl(hosterUrl)
            }

            listOf("mixdrop", "mixdroop").any { host.contains(it) } -> {
                mixDropExtractor.videoFromUrl(hosterUrl)
            }

            host.contains("maxstream") -> {
                maxStreamExtractor.videoFromUrl(hosterUrl)
            }

            host.contains("emturbovid") -> {
                emTurboExtractor.getVideos(hosterUrl)
            }

            else -> emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> = sortedWith(
        compareByDescending { listOf("javclan", "javplaya", "javlesbians").any { s -> it.hosterName.contains(s, true) } },
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareByDescending<Video> {
                listOf("javclan", "javplaya", "javlesbians", "streamwish", "wishembed").any { host ->
                    it.videoTitle.contains(host, ignoreCase = true) || it.videoUrl.contains(host, ignoreCase = true)
                }
            }.thenByDescending {
                it.videoTitle.contains(quality)
            },
        )
    }

    // ========================= Utilities =========================

    private fun getIDFromUrl(element: Elements): String? = element.attr("abs:href")
        .toHttpUrlOrNull()
        ?.pathSegments
        ?.firstOrNull()
        ?.toIntOrNull()
        ?.toString()
        ?.let { "/$it/" }

    private fun String?.pageNumberFromUrlOrNull() = this
        ?.let { PAGINATION_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    private suspend fun Call.awaitIgnoreCode(code: Int): Response = await().also { response ->
        if (!response.isSuccessful && response.code != code) {
            response.close()
            throw Exception("HTTP error ${response.code}")
        }
    }

    override fun getFilterList() = getFilters()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY,
            title = PREF_QUALITY_TITLE,
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        JavCoverFetcher.addPreferenceToScreen(screen)
    }

    companion object {
        const val PREFIX_ID = "id:"

        private val IFRAME_B64_REGEX = Regex(""""iframe_url":"([^"]+)"""")
        private val CID_REGEX = Regex("""cid:\s*['"]([^'"]+)['"]""")
        private val BASE_REGEX = Regex("""base:\s*['"]([^'"]+)['"]""")
        private val RTYPE_REGEX = Regex("""rtype:\s*['"]([^'"]+)['"]""")
        private val KEYS_REGEX = Regex("""keys:\s*\[([^]]+)]""")
        private val PAGINATION_REGEX = Regex("""/page/(\d+)""")

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("MMMM d, yyyy", Locale.US)
        }

        private const val PREF_QUALITY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480", "360")
        private val PREF_QUALITY_DEFAULT = PREF_QUALITY_VALUES.first()
    }
}
