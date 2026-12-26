package eu.kanade.tachiyomi.animeextension.es.monoschinos

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.catchingFlatMapBlocking
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element

@Source
abstract class MonosChinos :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Filemoon"
        private val SERVER_LIST = arrayOf(
            "Voe",
            "StreamWish",
            "Okru",
            "Upload",
            "FileLions",
            "Filemoon",
            "DoodStream",
            "MixDrop",
            "Streamtape",
            "Mp4Upload",
            "LuluStream",
        )

        private val EPISODE_SLUG_REGEX = Regex("-episodio-(\\d+|[\\d.]+)$")
        private val SUB_ES_REGEX = Regex("-sub-espanol$")
        private val QUALITY_REGEX = Regex("""(\d+)p""")
    }

    // ====================== POPULAR ======================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET("$baseUrl/animes?p=$page", headers)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val elements = document.select("li.ficha_efecto a")
        val nextPage = document.selectFirst(".pagination a:has(span:containsOwn(»))") != null
        val animeList = elements.mapNotNull { element ->
            SAnime.create().apply {
                title = element.selectFirst("h3")?.text() ?: return@mapNotNull null
                thumbnail_url = element.selectFirst("img")?.getImageUrl()
                setUrlWithoutDomain(element.attr("abs:href"))
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    // ====================== ÚLTIMOS EPISODIOS ======================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val url = if (page == 1) baseUrl else "$baseUrl?page=$page"
        return GET(url, headers)
    }

    private fun latestParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val episodeItems = document.select("ul.row.row-cols-xl-4.row-cols-lg-4.row-cols-md-3.row-cols-2 > li.col.mb-4")
        val animeList = episodeItems.mapNotNull { item ->
            val episodeLink = item.selectFirst("a") ?: return@mapNotNull null
            val episodeUrl = episodeLink.attr("abs:href")

            val episodeSlug = episodeUrl.substringAfter("/ver/").substringBefore("?")
            val animeSlugBase = episodeSlug.replace(EPISODE_SLUG_REGEX, "")
            val animeUrl = "/anime/$animeSlugBase-sub-espanol"

            val animeTitle = item.selectFirst("h2.fs-5")?.text() ?: return@mapNotNull null
            val genre = item.selectFirst("span.text-muted")?.text() ?: ""

            SAnime.create().apply {
                title = animeTitle
                setUrlWithoutDomain(animeUrl)
                description = genre
                thumbnail_url = item.selectFirst("img.lazy")?.getImageUrl()
            }
        }

        val nextPage = document.selectFirst(".pagination a:has(span:containsOwn(»))") != null
        return AnimesPage(animeList, nextPage)
    }

    // ====================== BÚSQUEDA ======================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = Filters.getSearchParameters(filters)
        return when {
            query.isNotBlank() -> GET("$baseUrl/buscar?q=$query&p=$page", headers)
            params.filter.isNotBlank() -> GET("$baseUrl/animes${params.getQuery()}&p=$page", headers)
            else -> popularRequest(page)
        }
    }

    private fun searchParse(response: Response) = popularParse(response)

    // ====================== DETALLE ======================

    private fun detailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1.fs-2.text-capitalize.text-light")?.text() ?: ""
            description = document.selectFirst("#profile-tab-pane .mb-3 p")?.text()
            genre = document.select("#profile-tab-pane .badge.bg-secondary").joinToString { it.text() }
            thumbnail_url = document.selectFirst(".d-none.d-sm-flex img.lazy")?.getImageUrl()
            status = run {
                val estadoElement = document.selectFirst(".col:has(.text-muted:contains(Estado)) div.ms-2 div:last-child")
                when (estadoElement?.text()) {
                    "Estreno", "En emisión" -> SAnime.ONGOING
                    "Finalizado" -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
            }
        }
    }

    // ====================== EPISODIOS ======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            updatedAnime = client.newCall(detailsRequest(anime)).awaitSuccess().use(::detailsParse).apply { url = anime.url }
        }
        if (fetchEpisodes) {
            updatedEpisodes = client.newCall(episodesRequest(anime)).awaitSuccess().use(::episodesParse)
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun episodesRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val referer = document.location()

        val ajaxUrl = document.selectFirst("section.caplist")?.attr("data-ajax")?.let {
            if (it.startsWith("http")) it else baseUrl + it
        } ?: return emptyList()

        val csrfToken = document.selectFirst("meta[name='csrf-token']")?.attr("content") ?: ""

        val episodeSlug = document.selectFirst("a[href^='/ver/']")?.attr("href")
            ?.substringAfter("/ver/")
            ?.substringBefore("-episodio-")
            ?: run {
                val animeSlug = referer.substringAfter("/anime/").substringBefore("?").substringBefore("#")
                animeSlug.replace(SUB_ES_REGEX, "")
            }
        if (episodeSlug.isBlank()) return emptyList()

        val episodes = mutableListOf<SEpisode>()
        var currentPage = 1
        var hasMore = true
        val maxPages = 200

        while (hasMore && currentPage <= maxPages) {
            val paginatedUrl = if (currentPage == 1) {
                ajaxUrl
            } else {
                val separator = if (ajaxUrl.contains("?")) "&" else "?"
                "$ajaxUrl${separator}page=$currentPage"
            }

            val formBody = FormBody.Builder()
                .add("_token", csrfToken)
                .build()

            val request = Request.Builder()
                .url(paginatedUrl)
                .post(formBody)
                .header("Referer", referer)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .build()

            val json = try {
                client.newCall(request).execute().parseAs<EpisodesDto>()
            } catch (_: Exception) {
                break
            }

            for (obj in json.eps) {
                val numStr = obj.num.toString()
                if (numStr.isBlank()) continue

                val episodeNumber = numStr.toFloatOrNull() ?: continue

                val urlNumber = if (episodeNumber % 1 == 0f) {
                    episodeNumber.toInt().toString()
                } else {
                    numStr
                }

                episodes.add(
                    SEpisode.create().apply {
                        name = if (episodeNumber % 1 == 0f) {
                            "Episodio ${episodeNumber.toInt()}"
                        } else {
                            "Episodio $numStr"
                        }
                        episode_number = episodeNumber
                        setUrlWithoutDomain("/ver/$episodeSlug-episodio-$urlNumber")
                    },
                )
            }

            val perpage = json.perpage?.toInt() ?: 0

            if (perpage == 0 || json.eps.size < perpage) {
                hasMore = false
            } else {
                currentPage++
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // ====================== VIDEOS ======================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videoRequest(episode: SEpisode) = GET(baseUrl + episode.url, headers)

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val serverButtons = document.select("button.play-video[data-player]")
        return serverButtons.mapNotNull { button ->
            val encoded = button.attr("data-player")
            if (encoded.isBlank()) return@mapNotNull null
            val decodedUrl = try {
                String(Base64.decode(encoded, Base64.DEFAULT))
            } catch (e: Exception) {
                null
            } ?: return@mapNotNull null

            val serverName = button.attr("data-server").takeIf { it.isNotBlank() }
                ?: button.text().takeIf { it.isNotBlank() }
                ?: ""

            serverName to decodedUrl
        }.catchingFlatMapBlocking { (serverName, url) ->
            serverVideoResolver(url, serverName)
        }
    }

    // ====================== EXTRACTORES ======================

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    private val conventions = listOf(
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "okru" to listOf("ok.ru", "okru"),
        "filemoon" to listOf("filemoon", "moonplayer", "moviesm4u", "files.im", "filemoon.sx"),
        "uqload" to listOf("uqload"),
        "mp4upload" to listOf("mp4upload"),
        "streamwish" to listOf("wishembed", "streamwish", "strwish", "wish", "kswplayer", "swhoi", "multimovies", "uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg"),
        "doodstream" to listOf("doodstream", "dood.", "ds2play", "doods.", "ds2video", "dooood", "d000d", "d0000d"),
        "mixdrop" to listOf("mixdrop"),
        "streamtape" to listOf("streamtape", "stp", "stape", "shavetape"),
        "lulu" to listOf("luluvdo", "lulu", "lulustream"),
    )

    private suspend fun serverVideoResolver(url: String, serverName: String = ""): List<Video> {
        val source = url.lowercase()
        val serverKey = serverName.lowercase()

        var matched = conventions.firstOrNull { (key, _) -> key == serverKey }?.first

        if (matched == null) {
            matched = conventions.firstOrNull { (_, aliases) ->
                aliases.any { it in source }
            }?.first
        }

        val effectiveMatched = matched ?: when {
            serverKey.contains("dood") -> "doodstream"
            serverKey.contains("filemoon") -> "filemoon"
            serverKey.contains("lulu") -> "lulu"
            else -> null
        }

        return when (effectiveMatched) {
            "voe" -> voeExtractor.videosFromUrl(url)
            "okru" -> okruExtractor.videosFromUrl(url)
            "filemoon" -> filemoonExtractor.videosFromUrl(url, prefix = "Filemoon:")
            "uqload" -> uqloadExtractor.videosFromUrl(url)
            "mp4upload" -> mp4uploadExtractor.videosFromUrl(url, headers)
            "streamwish" -> streamwishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish:$it" })
            "doodstream" -> doodExtractor.videosFromUrl(url, "DoodStream:")
            "mixdrop" -> mixdropExtractor.videosFromUrl(url)
            "streamtape" -> streamTapeExtractor.videosFromUrl(url)
            "lulu" -> luluExtractor.videosFromUrl(url, prefix = "LuluStream:")
            else -> universalExtractor.videosFromUrl(url, headers)
        }
    }

    // ====================== ORDEN ======================

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy<Video>(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ).reversed(),
        )
    }

    // ====================== AUXILIARES ======================

    private fun Element.getImageUrl(): String? = when {
        isValidUrl("data-src") -> attr("abs:data-src")
        isValidUrl("data-lazy-src") -> attr("abs:data-lazy-src")
        isValidUrl("srcset") -> attr("abs:srcset").substringBefore(" ")
        isValidUrl("src") -> attr("abs:src")
        else -> null
    }

    private fun Element.isValidUrl(attrName: String): Boolean {
        if (!hasAttr(attrName)) return false
        val url = attr(attrName)
        return url.isNotBlank() && !url.contains("anime.png")
    }

    // ====================== FILTROS ======================

    override fun getFilterList(): AnimeFilterList = Filters.FILTER_LIST

    // ====================== PREFERENCIAS ======================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }
}
