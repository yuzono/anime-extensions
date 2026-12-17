package eu.kanade.tachiyomi.animeextension.all.missav

import androidx.preference.PreferenceScreen
import aniyomi.lib.javcoverfetcher.JavCoverFetcher
import aniyomi.lib.javcoverfetcher.JavCoverFetcher.fetchHDCovers
import aniyomi.lib.m3u8server.AutoDetector
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.unpacker.Unpacker
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class MissAV :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    override val supportsLatest = true

    // Built on each use, so a change of the mirror preference applies at once
    private val docHeaders: Headers
        get() = headers.newBuilder().apply {
            set("Origin", baseUrl)
            set("Referer", "$baseUrl/")
        }.build()

    private val playlistExtractor: PlaylistUtils
        get() = PlaylistUtils(client, docHeaders)

    // Hosts of the playlists found so far: their segments carry junk blocks to strip
    private val streamHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override val streamInterceptors: List<StreamInterceptor> = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = url.host in streamHosts

            override fun intercept(chain: Interceptor.Chain): Response = stripJunk(chain.proceed(chain.request()))
        },
    )

    private fun stripJunk(response: Response): Response {
        val path = response.request.url.encodedPath
        val contentType = response.body.contentType()
        if (!response.isSuccessful || path.endsWith(".m3u8") || contentType?.subtype?.contains("mpegurl") == true) {
            return response
        }
        val data = response.body.use { it.bytes() }
        val skips = AutoDetector.detectInterleavedSkips(data)
        val body = if (skips.isEmpty()) {
            data.toResponseBody(contentType)
        } else {
            val output = Buffer()
            var cursor = 0
            for (range in skips) {
                if (range.first > cursor) output.write(data, cursor, range.first - cursor)
                cursor = range.last + 1
            }
            if (cursor < data.size) output.write(data, cursor, data.size - cursor)
            output.readByteArray().toResponseBody(contentType)
        }
        return response.newBuilder()
            .removeHeader("Content-Length")
            .body(body)
            .build()
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/en/today-hot?page=$page", docHeaders).use { listPageParse(it.asJsoup()) }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/en/new?page=$page", docHeaders).use { listPageParse(it.asJsoup()) }

    private fun listPageParse(document: Document): AnimesPage {
        val entries = document.select("div.thumbnail").map { element ->
            SAnime.create().apply {
                element.select("a.text-secondary").also {
                    setUrlWithoutDomain(it.attr("abs:href"))
                    title = it.text()
                }
                thumbnail_url = element.selectFirst("img")?.attr("abs:data-src")
            }
        }

        val hasNextPage = document.selectFirst("a[rel=next]") != null

        return AnimesPage(entries, hasNextPage)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            val genre = filters.firstInstanceOrNull<GenreList>()?.selected
            if (query.isNotEmpty()) {
                addEncodedPathSegments("en/search")
                addPathSegment(query.trim())
            } else if (genre != null) {
                addEncodedPathSegments(genre)
            } else {
                addEncodedPathSegments("en/new")
            }
            filters.firstInstanceOrNull<SortFilter>()?.selected?.let {
                addQueryParameter("sort", it)
            }
            addQueryParameter("page", page.toString())
        }.build()

        val document = client.get(url, docHeaders).use { it.asJsoup() }

        // No exact match: the site shows recommendations from its search API instead
        if (query.isNotEmpty() && document.selectFirst("div[x-data*=handleRecommendResponse]") != null) {
            return fallbackApiSearch(query.trim(), page)
        }

        return listPageParse(document)
    }

    private val recommMap: MutableMap<String, String> = ConcurrentHashMap()

    private suspend fun fallbackApiSearch(query: String, page: Int): AnimesPage {
        val recommId = recommMap[query]
        val response = if (page == 1 || recommId == null) {
            client.post(MissAvApi.searchURL(getUuid()), docHeaders, MissAvApi.searchData(query).toJsonRequestBody())
        } else {
            client.post(MissAvApi.recommURL(recommId), docHeaders, MissAvApi.recommData.toJsonRequestBody())
        }
        val data = response.parseAs<RecommendationsResponse>()
        recommMap[query] = data.recommId
        return data.toAnimePage()
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val body = MissAvApi.relatedData(getUuid(), anime.url.substringAfterLast("/"))
            .toJsonRequestBody()
        val animes = client.post(MissAvApi.relatedURL(), docHeaders, body)
            .parseAs<List<RelatedResponse>>()
            .flatMap { it.toAnimeList() }
        return listOf(Related("Related", animes))
    }

    override fun getFilterList() = getFilters()

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            val document = client.get(baseUrl + anime.url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
            withContext(Dispatchers.IO) { animeDetailsParse(document) }.apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Episode"
                },
            )
        } else {
            episodes
        },
    )

    // Blocking: the HD cover lookup makes its own requests
    private fun animeDetailsParse(document: Document): SAnime {

        val jpTitle = document.select("div.text-secondary span:contains(title) + span").text()
        val siteCover = document.selectFirst("video.player")?.attr("abs:data-poster")

        return SAnime.create().apply {
            title = document.selectFirst("h1.text-base")!!.text()
            genre = document.getInfo("/genres/")
            author = listOfNotNull(
                document.getInfo("/directors/"),
                document.getInfo("/makers/"),
            ).joinToString()
            artist = document.getInfo("/actresses/")
            status = SAnime.COMPLETED
            description = buildString {
                document.selectFirst("div.mb-1")?.text()?.also { append("$it\n") }

                document.getInfo("/labels/")?.also { append("\nLabel: $it") }
                document.getInfo("/series/")?.also { append("\nSeries: $it") }

                document.select("div.text-secondary:not(:has(a)):has(span)")
                    .eachText()
                    .forEach { append("\n$it") }
            }
            thumbnail_url = if (preferences.fetchHDCovers) {
                JavCoverFetcher.getCoverByTitle(jpTitle) ?: siteCover
            } else {
                siteCover
            }
        }
    }

    private fun Element.getInfo(urlPart: String) = select("div.text-secondary > a[href*=$urlPart]")
        .eachText()
        .joinToString()
        .takeIf(String::isNotBlank)

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }

        val playlists = document.selectFirst("script:containsData(function(p,a,c,k,e,d))")
            ?.data()
            ?.let(Unpacker::unpack)?.ifEmpty { null }
            ?: return emptyList()

        val masterPlaylist = playlists.substringAfter("source=\"").substringBefore("\";")
        masterPlaylist.toHttpUrlOrNull()?.host?.let(streamHosts::add)

        val videos = withContext(Dispatchers.IO) {
            playlistExtractor.extractFromHls(masterPlaylist, referer = "$baseUrl/")
        }
        videos.mapNotNull { it.videoUrl.toHttpUrlOrNull()?.host }.forEach(streamHosts::add)
        return videos.sortVideos().toHosterList()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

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

    private fun getUuid(): String = preferences.getString(PREF_UUID_KEY, null) ?: synchronized(this) {
        // Double-check pattern to avoid generating UUID if another thread already did
        preferences.getString(PREF_UUID_KEY, null) ?: run {
            val uuid = MissAvApi.generateUUID()
            preferences.edit().putString(PREF_UUID_KEY, uuid).apply()
            uuid
        }
    }

    companion object {
        private const val PREF_QUALITY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private val PREF_QUALITY_ENTRIES = listOf("720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = listOf("720", "480", "360")
        private val PREF_QUALITY_DEFAULT = PREF_QUALITY_VALUES.first()

        private const val PREF_UUID_KEY = "missav_uuid"
    }
}
