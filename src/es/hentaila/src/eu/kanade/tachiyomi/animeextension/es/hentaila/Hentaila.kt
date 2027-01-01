package eu.kanade.tachiyomi.animeextension.es.hentaila

import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.sendvidextractor.SendvidExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.es.hentaila.extractors.FireLoadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getIntOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.intOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Document
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class Hentaila :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val vipHosts: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        add(DEFAULT_VIP_HOST)
    }

    override val streamInterceptors: List<StreamInterceptor> = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl): Boolean = url.host in vipHosts &&
                (url.encodedPath.startsWith("/m3u8/") || url.encodedPath.startsWith("/segs/"))

            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                return if (request.url.encodedPath.startsWith("/segs/")) {
                    interceptVipSegment(chain, request)
                } else {
                    interceptVipPlaylist(chain, request)
                }
            }
        },
    )

    companion object {
        private const val CDN_BASE_URL = "https://cdn.hentaila.com"
        private const val DEFAULT_VIP_HOST = "cdn.hentaila.com"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = listOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private val SERVER_LIST = listOf(
            "VIP",
            "VidHide",
            "YourUpload",
            "Mp4Upload",
            "Voe",
            "StreamWish",
            "Arc",
            "BurstCloud",
            "Sendvid",
            "MediaFire",
            "FireLoad",
        )
        private val PREF_SERVER_DEFAULT = SERVER_LIST.first()

        private val MEDIA_ID_REGEX = Regex("""media/([^/?#]+)""")
        private val RESOLUTION_REGEX = Regex("""(\d+)p""")
        private val HLS_URI_REGEX = Regex("""URI="([^"]+)"""")
        private val PLAYLIST_MEDIA_TYPE = "application/vnd.apple.mpegurl".toMediaType()
        private val MP4_MEDIA_TYPE = "video/mp4".toMediaType()
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/catalogo/__data.json?order=popular&page=$page").let(::getAnimes)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/catalogo/__data.json?order=latest_released&page=$page").let(::getAnimes)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val urlBuilder = "$baseUrl/catalogo/__data.json".toHttpUrl().newBuilder()
        urlBuilder.addQueryParameter("page", page.toString())

        if (query.isNotEmpty()) {
            urlBuilder.addQueryParameter("search", query)
        } else {
            val filterList = filters.ifEmpty { getFilterList() }

            filterList.forEach { filter ->
                when (filter) {
                    is GenreFilter -> urlBuilder.addQueryParameter("genre", filter.toUriPart())

                    is OrderFilter -> urlBuilder.addQueryParameter("filter", filter.toUriPart())

                    is StatusOngoingFilter -> if (filter.state) {
                        urlBuilder.addQueryParameter("status", "emision")
                    }

                    is StatusCompletedFilter -> if (filter.state) {
                        urlBuilder.addQueryParameter("status", "finalizado")
                    }

                    is UncensoredFilter -> if (filter.state) {
                        urlBuilder.addQueryParameter("uncensored", "")
                    }

                    else -> {}
                }
            }
        }
        return client.get(urlBuilder.build()).let(::getAnimes)
    }

    private fun getAnimes(response: Response): AnimesPage {
        val document = response.parseAs<HentailaJsonDto>()

        for (doc in document.nodes) {
            if (doc?.uses?.searchParams != null) {
                val data = doc.data ?: continue
                val result = data.getOrNull(0)?.jsonObject ?: continue

                val resultsCode = result.getIntOrNull("results") ?: continue
                val animeIdJson = data.getOrNull(resultsCode)?.jsonArray ?: continue
                val animeIds = animeIdJson.mapNotNull { it.intOrNull }

                val paginationCode = result.getIntOrNull("pagination") ?: -1
                val pagination = data.getOrNull(paginationCode)?.jsonObject

                val currentPageCode = pagination?.getIntOrNull("currentPage") ?: -1
                val currentPage = data.getOrNull(currentPageCode)?.intOrNull ?: -1

                val totalPageCode = pagination?.getIntOrNull("totalPages") ?: -1
                val totalPage = data.getOrNull(totalPageCode)?.intOrNull ?: -1

                val animes = animeIds.mapNotNull { id ->
                    val currentAnimeDetails = data.getOrNull(id)?.jsonObject ?: return@mapNotNull null
                    val animeId = data.getString(currentAnimeDetails, "id")
                    val animeTitle = data.getString(currentAnimeDetails, "title") ?: return@mapNotNull null
                    val animeSynopsis = data.getString(currentAnimeDetails, "synopsis")
                    val animeSlug = data.getString(currentAnimeDetails, "slug") ?: return@mapNotNull null

                    SAnime.create().apply {
                        title = animeTitle
                        url = "/media/$animeSlug"
                        description = animeSynopsis
                        animeId?.let {
                            thumbnail_url = "$CDN_BASE_URL/covers/$it.jpg"
                        }
                        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    }
                }

                val hasNextPage = currentPage < totalPage
                return AnimesPage(animes, hasNextPage)
            }
        }
        return AnimesPage(emptyList(), false)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val (finalUrl, document) = client.get(getAnimeUrl(anime)).use { response ->
            response.request.url.toString() to response.asJsoup()
        }

        return SAnimeUpdate(
            anime = if (fetchDetails) parseAnimeDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodeList(document, finalUrl) else episodes,
        )
    }

    private fun parseAnimeDetails(document: Document, anime: SAnime): SAnime {
        val statusData = document.select("div.flex.flex-wrap.items-center.text-sm span")

        val currentStatus = if (statusData.any { it.text() == "En emisión" }) {
            SAnime.ONGOING
        } else {
            SAnime.COMPLETED
        }

        return SAnime.create().apply {
            url = anime.url
            thumbnail_url = document.selectFirst("img.object-cover.w-full.aspect-poster")
                ?.takeIf { it.attr("src").isNotBlank() }
                ?.absUrl("src")
                ?.takeIf { it.isNotEmpty() }
                ?: anime.thumbnail_url
            title = document.selectFirst(".grid.items-start h1.text-lead")?.text()!!
            description = document.select(".entry.text-lead.text-sm p").text()
            genre = document.select(".flex-wrap.items-center .btn.btn-xs.rounded-full:not(.sm\\:w-auto)")
                .joinToString { it.text() }
            status = currentStatus
        }
    }

    private fun parseEpisodeList(document: Document, animeUrl: String): List<SEpisode> {
        val animeId = MEDIA_ID_REGEX.find(animeUrl)?.groupValues?.get(1)?.lowercase() ?: ""
        return document.select("article.group\\/item").mapNotNull { element ->
            val epNum = element.select("div.bg-line.text-subs span").text()
            val episodeNumber = epNum.toFloatOrNull() ?: return@mapNotNull null
            SEpisode.create().apply {
                episode_number = episodeNumber
                name = "Episodio $epNum"
                url = "/media/$animeId/$epNum"
            }
        }.reversed()
    }

    private fun JsonArray.getString(obj: JsonObject, key: String): String? {
        val code = obj.getIntOrNull(key) ?: return null
        return getOrNull(code)?.stringOrNull
    }

    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val burstCloudExtractor by lazy { BurstCloudExtractor(client) }
    private val sendvidExtractor by lazy { SendvidExtractor(client, headers) }
    private val mediaFireExtractor by lazy { MediaFireExtractor(client, headers) }
    private val fireLoadExtractor by lazy { FireLoadExtractor(client) }
    private val vidhideExtractor by lazy { VidHideExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get("${getEpisodeUrl(episode)}/__data.json").parseAs<HentailaJsonDto>()
        val serverList = mutableListOf<VideoData>()

        for (each in document.nodes) {
            if (each?.uses?.params != null && each.uses.params.firstOrNull() == "number") {
                val data = each.data ?: continue
                val result = data.getOrNull(0)?.jsonObject ?: continue

                val embedsCode = result.getIntOrNull("embeds") ?: continue
                val embedData = data.getOrNull(embedsCode)?.jsonObject ?: continue

                val subEmbedDataCode = embedData.getIntOrNull("SUB") ?: continue
                val subEmbedVideoArray = data.getOrNull(subEmbedDataCode)?.jsonArray ?: continue

                val subEmbedVideoArrayList = subEmbedVideoArray.mapNotNull {
                    it.intOrNull
                }

                for (sourceCode in subEmbedVideoArrayList) {
                    val currentSourceData = data.getOrNull(sourceCode)?.jsonObject ?: continue

                    val serverName = data.getString(currentSourceData, "server") ?: continue
                    val serverUrl = data.getString(currentSourceData, "url") ?: continue
                    val canonicalName = canonicalServerName(serverName) ?: continue

                    serverList.add(VideoData(canonicalName, serverUrl))
                }
            }
        }

        val entries = serverList.distinctBy { it.name to it.url }
        if (entries.isEmpty()) return emptyList()

        val defaultServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
            ?.takeIf { it in SERVER_LIST }
            ?: PREF_SERVER_DEFAULT
        val activeEntry = entries.firstOrNull { it.name.equals(defaultServer, ignoreCase = true) }
            ?: entries.firstOrNull { it.name.equals(PREF_SERVER_DEFAULT, ignoreCase = true) }
            ?: entries.first()

        return entries.map { entry ->
            val isDefault = entry === activeEntry
            if (entry.name == "VIP") {
                val m3u8Url = entry.url.replace("/play/", "/m3u8/")
                Hoster(
                    hosterUrl = m3u8Url,
                    hosterName = entry.name,
                    videoList = if (isDefault) listOf(buildVipVideo(m3u8Url, preferred = true)) else null,
                    internalData = entry.name,
                    lazy = !isDefault,
                )
            } else {
                Hoster(
                    hosterUrl = entry.url,
                    hosterName = entry.name,
                    internalData = entry.name,
                    lazy = !isDefault,
                )
            }
        }.sortedWith(
            compareBy<Hoster> { it.lazy }
                .thenBy { SERVER_LIST.indexOf(it.hosterName).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE },
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val videos = when (hoster.internalData) {
            "VIP" -> listOf(buildVipVideo(hoster.hosterUrl, preferred = !hoster.lazy))
            "StreamWish" -> streamWishExtractor.videosFromUrl(hoster.hosterUrl, videoNameGen = { "StreamWish:$it" })
            "Mp4Upload" -> mp4uploadExtractor.videosFromUrl(hoster.hosterUrl, headers = headers, prefix = "Mp4Upload")
            "Voe" -> voeExtractor.videosFromUrl(hoster.hosterUrl)
            "Arc" -> listOf(Video(videoUrl = hoster.hosterUrl.substringAfter("#"), videoTitle = "Arc", initialized = true))
            "YourUpload" -> yourUploadExtractor.videoFromUrl(hoster.hosterUrl, headers = headers)
            "BurstCloud" -> burstCloudExtractor.videoFromUrl(hoster.hosterUrl, headers = headers)
            "Sendvid" -> sendvidExtractor.videosFromUrl(hoster.hosterUrl)
            "MediaFire" -> mediaFireExtractor.videosFromUrl(hoster.hosterUrl)
            "FireLoad" -> fireLoadExtractor.getVideoFromUrl(hoster.hosterUrl)
            "VidHide" -> vidhideExtractor.videosFromUrl(hoster.hosterUrl)
            else -> emptyList()
        }
        return videos.sortVideos().mapIndexed { index, video ->
            video.copy(preferred = !hoster.lazy && index == 0, initialized = true)
        }
    }

    private fun buildVipVideo(m3u8Url: String, preferred: Boolean): Video {
        m3u8Url.toHttpUrlOrNull()?.host?.let(vipHosts::add)
        return Video(
            videoUrl = m3u8Url,
            videoTitle = "VIP",
            headers = headers,
            preferred = preferred,
            initialized = true,
        )
    }

    private fun interceptVipSegment(chain: Interceptor.Chain, request: Request): Response {
        val url = request.url
        val path = url.encodedPath
        val isRewrittenMp4 = path.endsWith(".mp4", ignoreCase = true)
        val upstreamRequest = if (isRewrittenMp4) {
            request.newBuilder()
                .url(
                    url.newBuilder()
                        .encodedPath(path.dropLast(4) + ".html")
                        .build(),
                )
                .build()
        } else {
            request
        }
        val response = chain.proceed(upstreamRequest)
        if (!response.isSuccessful || !isRewrittenMp4) {
            return response
        }
        return response.newBuilder()
            .header("Content-Type", MP4_MEDIA_TYPE.toString())
            .body(
                response.body.source()
                    .asResponseBody(MP4_MEDIA_TYPE, response.body.contentLength()),
            )
            .build()
    }

    private fun interceptVipPlaylist(chain: Interceptor.Chain, request: Request): Response {
        val upstreamRequest = request.newBuilder()
            .removeHeader("Range")
            .removeHeader("Accept-Encoding")
            .build()
        val response = chain.proceed(upstreamRequest)
        if (response.code != 200 || request.method.equals("HEAD", ignoreCase = true)) {
            return response
        }
        val rewritten = rewriteVipPlaylist(response.body.string(), response.request.url)
        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .header("Content-Type", PLAYLIST_MEDIA_TYPE.toString())
            .body(rewritten.toResponseBody(PLAYLIST_MEDIA_TYPE))
            .build()
    }

    private fun rewriteVipPlaylist(playlist: String, baseUrl: HttpUrl): String = playlist
        .lineSequence()
        .joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> HLS_URI_REGEX.replace(line) { match ->
                    val rewritten = rewriteVipSegmentUrl(match.groupValues[1], baseUrl)
                    """URI="$rewritten""""
                }
                else -> rewriteVipSegmentUrl(trimmed, baseUrl)
            }
        }

    private fun rewriteVipSegmentUrl(rawUrl: String, baseUrl: HttpUrl): String {
        val resolved = baseUrl.resolve(rawUrl) ?: return rawUrl
        val path = resolved.encodedPath
        if (!path.startsWith("/m3u8/") && !path.startsWith("/segs/")) {
            return rawUrl
        }
        vipHosts.add(resolved.host)
        if (!path.startsWith("/segs/") || !path.endsWith(".html", ignoreCase = true)) {
            return rawUrl
        }
        return resolved.newBuilder()
            .encodedPath(path.dropLast(5) + ".mp4")
            .build()
            .toString()
    }

    private fun canonicalServerName(raw: String): String? = when (raw.lowercase()) {
        "vip" -> "VIP"
        "streamwish" -> "StreamWish"
        "mp4upload" -> "Mp4Upload"
        "voe" -> "Voe"
        "arc" -> "Arc"
        "yupi", "yourupload" -> "YourUpload"
        "burst", "burstcloud" -> "BurstCloud"
        "sendvid" -> "Sendvid"
        "mediafire" -> "MediaFire"
        "fireload" -> "FireLoad"
        "vidhide" -> "VidHide"
        else -> null
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
            ?.takeIf { it in QUALITY_LIST }
            ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { RESOLUTION_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
        GenreFilter(),
        AnimeFilter.Separator(),
        OrderFilter(),
        AnimeFilter.Separator(),
        StatusOngoingFilter(),
        StatusCompletedFilter(),
        AnimeFilter.Separator(),
        UncensoredFilter(),
    )

    private class StatusOngoingFilter : AnimeFilter.CheckBox("En Emisión")
    private class StatusCompletedFilter : AnimeFilter.CheckBox("Finalizado")
    private class UncensoredFilter : AnimeFilter.CheckBox("Sin Censura")

    private class OrderFilter :
        UriPartFilter(
            "Ordenar por",
            arrayOf(
                "<Seleccionar>" to "",
                "Populares" to "popular",
                "Recientes" to "recent",
            ),
        )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                "<Seleccionar>" to "",
                "3D" to "3d",
                "Ahegao" to "ahegao",
                "Anal" to "anal",
                "Casadas" to "casadas",
                "Chikan" to "chikan",
                "Ecchi" to "ecchi",
                "Enfermeras" to "enfermeras",
                "Futanari" to "futanari",
                "Escolares" to "escolares",
                "Gore" to "gore",
                "Hardcore" to "hardcore",
                "Harem" to "harem",
                "Incesto" to "incesto",
                "Juegos Sexuales" to "juegos-sexuales",
                "Milfs" to "milfs",
                "Maids" to "maids",
                "Netorare" to "netorare",
                "Ninfomanía" to "ninfomania",
                "Ninjas" to "ninjas",
                "Orgías" to "orgias",
                "Romance" to "romance",
                "Shota" to "shota",
                "Softcore" to "softcore",
                "Succubus" to "succubus",
                "Teacher" to "teacher",
                "Tentáculos" to "tentaculos",
                "Tetonas" to "tetonas",
                "Vanilla" to "vanilla",
                "Violación" to "violacion",
                "Vírgenes" to "virgenes",
                "Yaoi" to "yaoi",
                "Yuri" to "yuri",
                "Bondage" to "bondage",
                "Elfas" to "elfas",
                "Petit" to "petit",
                "Threesome" to "threesome",
                "Paizuri" to "paizuri",
                "Gal" to "gal",
                "Oyakodon" to "oyakodon",
            ),
        )

    private open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Default server",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = PREF_SERVER_DEFAULT,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
            default = PREF_QUALITY_DEFAULT,
        )
    }
}
