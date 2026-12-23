package eu.kanade.tachiyomi.animeextension.es.veranime

import android.net.Uri
import androidx.preference.PreferenceScreen
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.net.URLEncoder

@Source
abstract class VerAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request = GET("$baseUrl/animes/page/$page/?orderby=popular", headers)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val elements = document.select(".anime-card a, article a")
        val nextPage = document.select(".pagination .next, a.next").any()
        val siteHost = baseUrl.toHttpUrl().host

        val animeList = elements.mapNotNull { element ->
            val href = element.attr("abs:href")
            if (href.isBlank() || href.contains("/page/") || href.contains("/animes/") || !href.contains(siteHost)) return@mapNotNull null

            SAnime.create().apply {
                setUrlWithoutDomain(href)
                title = element.selectFirst("h3")?.text()?.trim()
                    ?: element.selectFirst("img")?.attr("alt")?.trim() ?: "Anime"
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
            }
        }

        return AnimesPage(animeList, nextPage)
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request = GET("$baseUrl/animes/page/$page/", headers)

    private fun latestParse(response: Response): AnimesPage = popularParse(response)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String): Request = if (query.isNotBlank()) {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        GET("$baseUrl/page/$page/?s=$encodedQuery", headers)
    } else {
        popularRequest(page)
    }

    private fun searchParse(response: Response): AnimesPage = popularParse(response)

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        return client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.useAsJsoup()
            SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document, response.request.url.toString()).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesParse(document, response.request.url.toString()) else episodes,
            )
        }
    }

    private fun detailsParse(document: Document, pageUrl: String): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")?.text()?.trim() ?: "Anime"
        description =
            document.selectFirst(".anime-hero-description, .sinopsis, .description, p.desc, .info p, .pelicula-overview p")?.text()
        genre = document.select("a[href*=\"categoria\"]").map { it.text().trim() }.distinct().joinToString()
        status = parseStatus(
            document.selectFirst("div.anime-info-label:contains(Estado) span, div.anime-info-label:contains(Estado), .status")
                ?.text()?.replace("Estado", "", true)?.trim(),
        )
        if (status == SAnime.UNKNOWN && pageUrl.contains("/pelicula/")) {
            status = SAnime.COMPLETED
        }
    }

    private fun parseStatus(status: String?): Int = when (status?.lowercase()) {
        "en emision", "en emisión" -> SAnime.ONGOING
        "finalizado" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================

    private fun episodesParse(document: Document, pageUrl: String): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()

        // Some series group episodes into seasons
        val groups = document.select(".temporada-group")

        if (groups.isNotEmpty()) {
            val formatSeason = groups.size > 1
            groups.forEach { group ->
                val seasonNumber = group.selectFirst(".temporada-badge, .temporada-name")?.text()?.let { text ->
                    Regex("""\d+""").find(text)?.value?.toIntOrNull()
                }
                val seasonPrefix = if (formatSeason && seasonNumber != null) {
                    "S${seasonNumber.toString().padStart(2, '0')} "
                } else {
                    ""
                }

                group.select(".capitulo-card-link, a[href*=\"capitulo\"], a[href*=\"episodio\"]").forEach { element ->
                    parseEpisodeElement(element, seasonPrefix)?.let { episodes.add(it) }
                }
            }
        } else {
            document.select(".capitulo-card-link, a[href*=\"capitulo\"], a[href*=\"episodio\"]").forEach { element ->
                parseEpisodeElement(element, "")?.let { episodes.add(it) }
            }
        }

        if (episodes.isEmpty() && document.selectFirst(".iframe-wrapper") != null) {
            episodes.add(
                SEpisode.create().apply {
                    name = "Película"
                    setUrlWithoutDomain(pageUrl)
                    episode_number = 1f
                },
            )
        }

        return episodes
    }

    private fun parseEpisodeElement(element: org.jsoup.nodes.Element, seasonPrefix: String): SEpisode? {
        val href = element.attr("abs:href")
        val text = element.text().trim()
        if (href.isBlank() || href.contains("proximos-capitulos") ||
            element.hasClass("ver-ahora") ||
            text.contains(
                "ver ahora",
                true,
            )
        ) {
            return null
        }

        return SEpisode.create().apply {
            name = seasonPrefix + text.ifBlank { "Capítulo" }
            setUrlWithoutDomain(href)

            val episodeNumber =
                Regex("""(?i)(?:capitulo|episodio)\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            if (episodeNumber != null) {
                episode_number = episodeNumber
            } else {
                Regex("""(?:capitulo|episodio)-(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let {
                    episode_number = it
                }
            }
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val iframes = document.select("iframe[src], iframe[data-src]")

        return iframes.parallelCatchingFlatMapBlocking { iframe ->
            val src = iframe.attr("abs:src").ifEmpty { iframe.attr("abs:data-src") }
            if (src.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val parentItem = iframe.closest(".iframe-item")
            val language =
                parentItem?.selectFirst("span:contains(Idioma:)")?.text()?.substringAfter("Idioma:")?.trim() ?: ""

            val videos = serverVideoResolver(src)
            if (language.isNotBlank()) {
                videos.map {
                    Video(videoUrl = it.videoUrl, videoTitle = "[$language] ${it.videoTitle}", headers = it.headers, subtitleTracks = it.subtitleTracks, audioTracks = it.audioTracks)
                }
            } else {
                videos
            }
        }
    }

    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val pixeldrainExtractor by lazy { PixelDrainExtractor() }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val unsBioExtractor by lazy { UnsBioExtractor(client, headers) }

    private suspend fun serverVideoResolver(url: String): List<Video> = when {
        arrayOf("ok.ru", "okru").any { url.contains(it, true) } -> okruExtractor.videosFromUrl(url)
        arrayOf("filelions", "lion", "fviplions").any {
            url.contains(
                it,
                true,
            )
        } -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "FileLions:$it" })

        arrayOf("wishembed", "streamwish", "strwish", "wish").any {
            url.contains(
                it,
                true,
            )
        } -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish:$it" })

        url.contains("animeav1.uns.bio", true) -> unsBioExtractor.videosFromUrl(url)

        arrayOf("vidhide", "streamhide", "guccihide", "streamvid").any {
            url.contains(
                it,
                true,
            )
        } -> vidHideExtractor.videosFromUrl(url)

        Uri.parse(url).host?.let { host ->
            host.equals("voe.sx", true) || host.endsWith(".voe.sx", true)
        } == true -> voeExtractor.videosFromUrl(url)

        Uri.parse(url).host?.let { host ->
            host.equals("yourupload.com", true) || host.endsWith(".yourupload.com", true)
        } == true -> yourUploadExtractor.videoFromUrl(
            url,
            headers = headers,
        )

        url.contains("zilla-networks", true) -> {
            if (url.contains("/play/")) {
                val base = url.substringBefore("/play/")
                val id = url.substringAfter("/play/").substringBefore("?")
                val m3u8Url = "$base/m3u8/$id"
                val headers = headers.newBuilder()
                    .set("Referer", "$base/")
                    .build()
                listOf(Video(videoUrl = m3u8Url, videoTitle = "Zilla-Networks", headers = headers))
            } else {
                vidGuardExtractor.videosFromUrl(url)
            }
        }

        arrayOf("vembed", "guard", "listeamed", "bembed", "vgfplay").any {
            url.contains(
                it,
                true,
            )
        } -> vidGuardExtractor.videosFromUrl(url)

        arrayOf("mp4upload.com").any { url.contains(it, true) } -> mp4uploadExtractor.videosFromUrl(url, headers)
        arrayOf("pixeldrain.com").any { url.contains(it, true) } -> pixeldrainExtractor.videosFromUrl(url)
        else -> universalExtractor.videosFromUrl(url, headers)
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = PREF_QUALITY_TITLE,
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_ENTRIES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return this.sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p")
    }
}
