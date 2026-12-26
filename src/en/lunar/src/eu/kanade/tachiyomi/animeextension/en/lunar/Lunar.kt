package eu.kanade.tachiyomi.animeextension.en.lunar

import android.util.Log
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.HlsVariant
import aniyomi.lib.playlistutils.parseHlsMasterPlaylist
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Lunar :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder().set("Referer", "$baseUrl/")

    override val streamInterceptors = listOf(SubtitleInterceptor())

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Latest ===============================

    private val latestCursors = ConcurrentHashMap<Int, String>()

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = "$baseUrl/api/anime/latest-aired".toHttpUrl().newBuilder().apply {
            addQueryParameter("limit", "60")
            if (page > 1) addQueryParameter("cursor", latestCursors[page] ?: throw Exception("Refresh the list to load more"))
        }.build()

        val latest = client.get(url).parseAs<LatestDto>()
        latest.nextCursor?.let { latestCursors[page + 1] = it }
        return AnimesPage(
            latest.data.mapNotNull { it.toSAnimeOrNull() }.distinctBy { it.url },
            latest.hasMore && latest.nextCursor != null,
        )
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null && queryUrl.host == baseUrl.toHttpUrl().host) return animeByUrl(queryUrl.pathSegments)

        val text = query.trim()
        val params = filters.toParams()
        // The catalogue refuses shorter texts, except in scripts such as Japanese
        val tooShort = text.isNotEmpty() && text.toByteArray().size < 3
        if (page > 1 || text.isEmpty() || params.isNotEmpty()) {
            if (tooShort) throw Exception("Search for at least 3 characters or reset the filters")
            return fetchCatalog(page, text, params)
        }

        val catalog = if (tooShort) null else withTimeoutOrNull(API_TIMEOUT) { catching { fetchCatalog(1, text, params) } }
        catalog?.getOrNull()?.takeIf { it.animes.isNotEmpty() }?.let { return it }
        return catching { fetchQuickSearch(text) }.getOrNull()
            ?: catalog?.getOrThrow()
            ?: throw Exception("The site's search is down")
    }

    private fun AnimeFilterList.toParams(): List<Pair<String, String>> = buildList {
        this@toParams.filterIsInstance<SelectFilter>().forEach { add(it.param to it.value) }
        this@toParams.firstInstanceOrNull<YearFilter>()?.let { add("year" to it.state.trim()) }
        this@toParams.firstInstanceOrNull<GenreFilter>()?.let {
            add("genres" to it.included.joinToString(","))
            add("excludedGenres" to it.excluded.joinToString(","))
        }
    }.filter { (_, value) -> value.isNotEmpty() }

    private suspend fun fetchCatalog(page: Int, text: String, params: List<Pair<String, String>>): AnimesPage {
        val url = "$API_URL/animes/vermillion/catalog".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("perPage", "30")
            if (text.isNotEmpty()) addQueryParameter("query", text)
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()

        val catalog = client.get(url).parseAs<DataDto<CatalogDto>>().data
        return AnimesPage(catalog.items.mapNotNull { it.toSAnimeOrNull() }, catalog.hasNextPage)
    }

    /** The search box of the site: the best 20 matches only, but also for short and Japanese texts. */
    private suspend fun fetchQuickSearch(text: String): AnimesPage {
        val url = "$API_URL/anidb/search".toHttpUrl().newBuilder().addQueryParameter("q", text).build()
        return AnimesPage(client.get(url).parseAs<CatalogDto>().items.mapNotNull { it.toSAnimeOrNull() }, false)
    }

    private suspend fun animeByUrl(pathSegments: List<String>): AnimesPage {
        val id = pathSegments.getOrNull(1)
            ?.takeIf { pathSegments.first() == "anime" && it.toIntOrNull() != null }
            ?: throw Exception("Unsupported url")
        val anime = fetchInfo(id).toSAnime("/anime/$id").apply { initialized = true }
        return AnimesPage(listOf(anime), false)
    }

    override fun getFilterList() = AnimeFilterList(
        SortFilter(),
        FormatFilter(),
        StatusFilter(),
        SeasonFilter(),
        YearFilter(),
        CountryFilter(),
        GenreFilter(),
    )

    // ========================= Details & Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val details = async { if (fetchDetails) fetchInfo(anime.id).toSAnime(anime.url) else anime }
        val newEpisodes = async { if (fetchEpisodes) fetchEpisodes(anime) else episodes }
        SAnimeUpdate(details.await(), newEpisodes.await())
    }

    private val SAnime.id get() = url.substringAfterLast('/')

    private suspend fun fetchInfo(id: String): InfoDto = client.get("$API_URL/animes/vermillion/info?id=$id").parseAs()

    /** The Lunar server and the other servers each have episodes the others don't. */
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = coroutineScope {
        val lunar = async {
            client.get("$baseUrl/api/anime/3rdprovider?anilist_id=${anime.id}").parseAs<DataDto<List<LunarEpisodeDto>>>().data
        }
        val listed = fetchListedEpisodes(anime.id).map { it.toSEpisode(anime.url) }

        (listed + lunar.await().map { it.toSEpisode(anime.url) })
            .distinctBy { it.url }
            .sortedByDescending { it.episode_number }
    }

    // A title that nobody opened lately takes the API up to 31 seconds, for either list
    private val episodesClient by lazy { client.newBuilder().readTimeout(45.seconds).build() }

    private suspend fun fetchListedEpisodes(id: String): List<EpisodeDto> = coroutineScope {
        val full = async { fetchFullEpisodes(id) }
        withTimeoutOrNull(4.seconds) { full.await() }.orNullIfEmpty()?.let { return@coroutineScope it }

        // Fewer details, but it often works when the full list fails
        val short = async { catching { fetchShortEpisodes(id) } }
        val listed = withTimeoutOrNull(8.seconds) { full.await() }.orNullIfEmpty()
            // Then whichever comes first, or the other one when that has no episodes
            ?: select {
                full.onAwait { it.orNullIfEmpty() }
                short.onAwait { it.getOrNull().orNullIfEmpty() }
            }
            ?: short.await().getOrNull().orNullIfEmpty()
            ?: full.await().orNullIfEmpty()
            // If both fail, so does the refresh: a list without these episodes would make the app remove them
            ?: short.await().getOrThrow()
        coroutineContext.cancelChildren()
        listed
    }

    private fun List<EpisodeDto>?.orNullIfEmpty() = takeUnless { it.isNullOrEmpty() }

    private suspend fun fetchShortEpisodes(id: String): List<EpisodeDto> = episodesClient.get("$EPISODES_URL/lite?id=$id", ensureSuccess = false).use { response ->
        when {
            response.isSuccessful -> response.parseAs<DataDto<List<EpisodeDto>>>().data
            response.isUnknownTitle() -> emptyList()
            else -> throw Exception("HTTP error ${response.code}")
        }
    }

    /** Null when the API fails. */
    private suspend fun fetchFullEpisodes(id: String): List<EpisodeDto>? = catching {
        episodesClient.get("$EPISODES_URL?id=$id", ensureSuccess = false).use { response ->
            when {
                response.isSuccessful -> response.parseAs<DataDto<List<EpisodeDto>>>().data.also { cacheEpisodes(id, it) }
                response.isUnknownTitle() -> emptyList()
                else -> null
            }
        }
    }.getOrNull()

    /** Whether the title is only on the Lunar server, if at all. */
    private fun Response.isUnknownTitle() = "Could not resolve" in body.string()

    // The list is up to 2 MB, so keep what the player needs from the last one
    private class EpisodeServers(val animeId: String, val servers: Map<Int, Map<String, List<String>>>)

    @Volatile
    private var episodeServers: EpisodeServers? = null

    private fun cacheEpisodes(id: String, episodes: List<EpisodeDto>) {
        episodeServers = EpisodeServers(id, episodes.associate { it.number to it.servers })
    }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val info = fetchInfo(anime.id)
        val relations = info.relations.orEmpty().mapNotNull { it.toSAnimeOrNull() }.distinctBy { it.url }
        val recommendations = info.recommendations.orEmpty().mapNotNull { it.toSAnimeOrNull() }.distinctBy { it.url }
            .filter { anime -> relations.none { it.url == anime.url } }
        return listOf(Related("Relations", relations), Related("Recommendations", recommendations))
            .filter { it.animes.isNotEmpty() }
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = coroutineScope {
        // /anime/<id>/1/<number>
        val (id, _, number) = episode.url.split('/').takeLast(3)
        val episodeNumber = number.toInt()

        val lunar = async { catching { fetchLunarStream(id, episodeNumber) } }
        val others = catching { fetchServers(id, episodeNumber) }

        val hosters = buildList {
            lunar.await().getOrNull()?.let { stream ->
                val types = listOfNotNull(TYPE_SUB, TYPE_DUB.takeIf { stream.hasDub == true })
                add(HosterData(id, episodeNumber, SERVER_LUNAR, types, stream))
            }
            others.getOrNull()?.forEach { (server, types) -> add(HosterData(id, episodeNumber, server, types)) }
        }
        if (hosters.isEmpty()) {
            throw lunar.await().exceptionOrNull() ?: others.exceptionOrNull() ?: Exception("No server has this episode yet")
        }

        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
        hosters.sortedByDescending { it.server == preferredServer }.map {
            Hoster(
                hosterName = it.server.replaceFirstChar(Char::uppercase),
                internalData = it.toJsonString(),
            )
        }
    }

    private suspend fun <T> catching(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("Lunar", "A request failed", e)
        Result.failure(e)
    }

    private suspend fun fetchServers(id: String, number: Int): Map<String, List<String>> {
        cachedServers(id, number)?.let { return it }
        // Without the list, let the player try every server
        val episodes = withTimeoutOrNull(API_TIMEOUT) { fetchFullEpisodes(id) } ?: return SERVERS.associateWith { listOf(TYPE_SUB, TYPE_DUB) }
        return episodes.firstOrNull { it.number == number }?.servers.orEmpty()
    }

    private fun cachedServers(id: String, number: Int) = episodeServers
        ?.takeIf { it.animeId == id }
        ?.servers?.get(number)
        ?.takeIf { it.isNotEmpty() }

    /** Null when the server doesn't have the episode. */
    private suspend fun fetchLunarStream(id: String, number: Int): LunarStreamDto? {
        val url = "$API_URL/3rdprovider?anilist=$id&episode=$number&m3u8=true&a=0&audio=sub"
        val stream = client.get(url, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) {
                if ("access_id" in response.body.string()) return null
                throw Exception("HTTP error ${response.code}")
            }
            response.parseAs<LunarResponseDto>().streamData ?: return null
        }
        // The key changes every few minutes, but the stream's url ends with the token that the
        // thumbnails' url has in the clear
        stream.thumbnailsVttUrl?.toHttpUrlOrNull()?.queryParameter("token")
            ?.takeUnless { stream.m3u8Url.startsWith("http") }
            ?.let { StreamCipher.recoverKey(stream.m3u8Url, it) }
            ?.let { key ->
                streamKey = key
                stream.m3u8Url = StreamCipher.decode(stream.m3u8Url, key)
            }
        return stream
    }

    // =============================== Videos ===============================

    @Volatile
    private var streamKey: ByteArray? = null

    private suspend fun decodeStreamUrl(encoded: String): String {
        if (encoded.startsWith("http")) return encoded
        streamKey?.let { StreamCipher.decode(encoded, it) }?.takeIf { it.startsWith("https://") }?.let { return it }

        // All servers share the key, which any stream of the Lunar server gives away
        KEY_TITLES.forEach { id ->
            catching { fetchLunarStream(id, 1) }
            streamKey?.let { StreamCipher.decode(encoded, it) }?.takeIf { it.startsWith("https://") }?.let { return it }
        }
        throw Exception("Couldn't decode the stream url")
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val videos = when (val stream = data.stream) {
            null -> data.types.parallelCatchingFlatMap { fetchServerVideos(data, it) }
            else -> fetchLunarVideos(stream, data.types)
        }

        val preferredType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT)!!
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return videos.sortedWith(
            compareByDescending<Video> { it.videoTitle.startsWith(preferredType, ignoreCase = true) }
                // The best one up to the preferred quality, then the closest one above it
                .thenBy { video ->
                    val quality = video.resolution ?: 0
                    if (quality <= preferredQuality) preferredQuality - quality else quality * 10
                },
        )
    }

    private suspend fun fetchLunarVideos(stream: LunarStreamDto, types: List<String>): List<Video> {
        val url = decodeStreamUrl(stream.m3u8Url)
        val token = url.toHttpUrl().queryParameter("token")
        // The links in the playlist expire after two minutes, too soon to switch to another
        // quality. The playlist's own token opens them too, and lasts for hours.
        val variants = fetchVariants(url, headers) { playlist ->
            if (token == null) playlist else TOKEN_REGEX.replace(playlist) { "token=$token" }
        }
        val subtitles = stream.subtitles.orEmpty().mapNotNull { it.toSubtitleOrNull() }.toTracks()
        val timestamps = stream.chapters.orEmpty().mapNotNull { it.toTimeStampOrNull() }
        return types.flatMap { type ->
            variants.map { it.toVideo(type, headers, subtitles, timestamps, stream.thumbnailsVttUrl) }
        }
    }

    private suspend fun fetchServerVideos(data: HosterData, type: String): List<Video> {
        val url = "$API_URL/animes/vermillion/sources?id=${data.animeId}&host=${data.server}&epNum=${data.episode}&type=$type"
        val sources = client.get(url).parseAs<DataDto<SourcesDto>>().data
        val streamHeaders = streamHeaders(data.server, sources)
        val subtitles = sources.subtitles.orEmpty().mapNotNull { it.toSubtitleOrNull() }.toTracks()
        val thumbnails = sources.thumbnails?.firstNotNullOfOrNull { it.url }

        return sources.sources.orEmpty().flatMap { source ->
            fetchVariants(decodeStreamUrl(source.url), streamHeaders).map {
                it.toVideo(type, streamHeaders, subtitles, sources.timestamps, thumbnails)
            }
        }
    }

    private fun streamHeaders(server: String, sources: SourcesDto): Headers = when (server) {
        // The Referer that the API gives is refused for the segments, and so is a missing Origin
        SERVER_SORA -> refererHeaders("https://krussdomi.com/", "https://krussdomi.com")
        // No Origin of our own: Nero's segments fail with any
        else -> refererHeaders(sources.headers?.get("Referer") ?: "$baseUrl/", sources.headers?.get("Origin"))
    }

    private fun refererHeaders(referer: String, origin: String? = null): Headers = headersBuilder()
        .set("Referer", referer)
        .apply { origin?.let { set("Origin", it) } }
        .build()

    private suspend fun fetchVariants(url: String, headers: Headers, transform: (String) -> String = { it }): List<HlsVariant> {
        val playlist = transform(client.get(url, headers).use { it.body.string() })
        return parseHlsMasterPlaylist(url, playlist) ?: listOf(HlsVariant(url, emptyMap(), emptyList(), emptyList()))
    }

    private fun HlsVariant.toVideo(
        type: String,
        headers: Headers,
        subtitles: List<Track>,
        timestamps: List<TimeStamp>,
        thumbnailsUrl: String?,
    ): Video {
        val quality = quality
        return Video(
            videoUrl = url,
            videoTitle = "${type.replaceFirstChar(Char::uppercase)} - ${quality?.let { "${it}p" } ?: "Auto"}",
            resolution = quality,
            headers = headers,
            subtitleTracks = subtitles + subtitleTracks,
            audioTracks = audioTracks.forType(type),
            timestamps = timestamps,
            internalData = thumbnailsUrl.orEmpty(),
        )
    }

    /** A stream can have both languages, and the app would pick English by itself on a sub video. */
    private fun List<Track>.forType(type: String): List<Track> {
        val (english, others) = partition { it.lang.startsWith("English", ignoreCase = true) }
        return if (type == TYPE_DUB) english + others else others.ifEmpty { english }
    }

    // Letterboxed streams, such as 1920x800, count as their full-frame quality
    private val HlsVariant.quality: Int?
        get() {
            val (width, height) = attributes["RESOLUTION"]?.split('x')?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.size == 2 } ?: return null
            val fullHeight = maxOf(height, width * 9 / 16)
            return QUALITIES.minBy { abs(it - fullHeight) }
        }

    private fun List<Subtitle>.toTracks() = sortedBy { it.rank }.map { it.track }

    // ============================= Thumbnails =============================

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val url = video.internalData.toHttpUrlOrNull() ?: return null
        val fromLunar = "thumbnails_vtt" in url.pathSegments
        // The other servers all use MegaPlay's previews, whatever the video comes from
        val trackHeaders = if (fromLunar) headers else refererHeaders("https://megaplay.buzz/")
        val vtt = client.get(url, trackHeaders).use { it.body.string() }
        // The Lunar server's images are below the track's own path
        val imageBase = if (fromLunar) url.newBuilder().addPathSegment("").build() else url
        return VideoThumbnails.fromVtt(vtt, imageBase, trackHeaders)
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            default = PREF_TYPE_DEFAULT,
            title = "Preferred audio",
            summary = "%s",
            entries = listOf("Sub", "Dub"),
            entryValues = listOf(TYPE_SUB, TYPE_DUB),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = (listOf(SERVER_LUNAR) + SERVERS).map { it.replaceFirstChar(Char::uppercase) },
            entryValues = listOf(SERVER_LUNAR) + SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = PREF_QUALITIES.map { "${it}p" },
            entryValues = PREF_QUALITIES.map { it.toString() },
        )
    }

    companion object {
        private const val API_URL = "https://api.lunarx.cz/api"
        private const val EPISODES_URL = "$API_URL/animes/v2/vermillion/episodes"

        // Healthy answers take a second or two; broken ones 20 seconds and more
        private val API_TIMEOUT = 12.seconds

        private val TOKEN_REGEX = Regex("""token=[^&"\s]+""")

        private const val SERVER_LUNAR = "lunar"
        private const val SERVER_SORA = "sora"
        private val SERVERS = listOf("nero", "yuki", "zuna", SERVER_SORA)

        // Attack on Titan, Demon Slayer, One Piece
        private val KEY_TITLES = listOf("16498", "101922", "21")

        private val PREF_QUALITIES = listOf(1080, 720, 480, 360)
        private val QUALITIES = listOf(2160, 1440, 1080, 720, 480, 360, 240, 144)

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_DEFAULT = TYPE_SUB
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = SERVER_LUNAR
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
