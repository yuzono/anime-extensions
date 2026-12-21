package eu.kanade.tachiyomi.animeextension.en.asiaflix

import android.util.Base64
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

@Source
abstract class AsiaFlix : AniSource() {

    override val supportsLatest = true

    private val apiUrl = "https://api.asiaflix.net/v1"

    private val apiHeaders
        get() = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .set("X-Access-Control", "web")
            .build()

    // the site's HLS/MP4 proxy 403s requests without these
    private val siteHeaders
        get() = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()

    // the stream resolver hangs on some servers; the player gives up on it and falls back to the embed
    private val streamApiClient by lazy {
        client.newBuilder()
            .callTimeout(STREAM_API_TIMEOUT, TimeUnit.SECONDS)
            .build()
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage("$apiUrl/drama/list?type=popular&page=$page&limit=$LIMIT".toHttpUrl())

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimesPage("$apiUrl/drama/dynamic-fetch?type=latest%20updates&page=$page&limit=$LIMIT".toHttpUrl())

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$apiUrl/drama/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page", page.toString())
                .build()
        } else {
            "$apiUrl/drama/list".toHttpUrl().newBuilder().apply {
                addQueryParameter("type", "popular")
                filters.filterIsInstance<Filters.QueryFilter>().forEach { filter ->
                    filter.value()?.let { addQueryParameter(filter.parameter, it) }
                }
                addQueryParameter("page", page.toString())
                addQueryParameter("limit", LIMIT.toString())
            }.build()
        }

        return fetchAnimesPage(url)
    }

    override fun getFilterList() = Filters.getFilterList()

    private suspend fun fetchAnimesPage(url: HttpUrl): AnimesPage {
        val result = client.get(url, apiHeaders).parseAs<PagedDto>()
        return AnimesPage(result.body.map(EntryDto::toSAnime), result.hasNext)
    }

    // =========================== Anime Details ============================
    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/drama/${anime.url}"

    // a refresh must see new episodes; the hoster list may reuse a recent copy
    private suspend fun fetchEntry(slug: String, cacheControl: CacheControl = CacheControl.FORCE_NETWORK): EntryDto {
        val url = "$apiUrl/drama/detail".toHttpUrl().newBuilder()
            .addQueryParameter("slug", slug)
            .build()
        return client.get(url, apiHeaders, cacheControl).parseAs<EntryDto>()
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val entry = fetchEntry(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                entry.toSAnimeDetails().apply {
                    url = anime.url
                    initialized = true
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodesParse(entry) else episodes,
        )
    }

    // ============================== Episodes ==============================
    private fun episodesParse(entry: EntryDto): List<SEpisode> = entry.episodes.orEmpty()
        .map { episode ->
            val number = episode.number.toString().removeSuffix(".0")
            val type = episode.type?.uppercase(Locale.ROOT)
            SEpisode.create().apply {
                // the site lists some episodes twice, so the url is keyed by number and type, not by its embeds
                url = "/drama/${entry.slug}/episode-$number" + (episodeTypeKey(type)?.let { "#$it" } ?: "")
                name = "Episode $number"
                episode_number = episode.number
                scanlator = type
                date_upload = parseDate(episode.epUploadDate)
            }
        }
        .distinctBy { it.url }
        .sortedByDescending { it.episode_number }

    // the api sends "…T15:03:58Z", "…T15:03:58.005Z" and "…T15:03:58+07:00"
    private fun parseDate(date: String?): Long = date?.let {
        dateFormat.tryParse(it).takeIf { time -> time != 0L } ?: dateFormatNoMillis.tryParse(it)
    } ?: 0L

    /** Sub is the default type and isn't kept in the url; any other type (raw) is kept in the fragment. */
    private fun episodeTypeKey(type: String?): String? = type?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() && it != "SUB" }?.lowercase(Locale.ROOT)

    override fun getEpisodeUrl(episode: SEpisode): String = if (episode.url.startsWith("/drama/")) {
        baseUrl + episode.url.substringBefore('#')
    } else {
        baseUrl
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val streams = if (episode.url.startsWith("/drama/")) {
            val url = (baseUrl + episode.url).toHttpUrl()
            val slug = url.pathSegments[1]
            val number = url.pathSegments[2].removePrefix("episode-").toFloat()
            val type = url.fragment

            fetchEntry(slug, ENTRY_CACHE).episodes.orEmpty()
                .filter { it.number == number && episodeTypeKey(it.type) == type }
                .flatMap { it.streamUrls.orEmpty() }
        } else {
            legacyStreams(episode.url)
        }

        val names = mutableMapOf<String, Int>()
        return streams
            .filter { it.url.isNotBlank() }
            .distinctBy { it.url }
            .map { stream ->
                val name = serverName(stream.source)
                val count = (names[name] ?: 0) + 1
                names[name] = count
                Hoster(
                    hosterUrl = stream.url,
                    hosterName = if (count > 1) "$name $count" else name,
                    internalData = stream.source,
                )
            }
    }

    private fun legacyStreams(url: String): List<StreamUrlDto> = runCatching {
        Base64.decode(url, Base64.NO_WRAP).decodeToString().parseAs<LegacyEpisodePayload>().urls
    }.getOrDefault(emptyList())

    /** "vidmoly" → "VidMoly", "asiaflix-drama123.tv-streamwish" → "StreamWish (drama123.tv)". */
    private fun serverName(source: String): String {
        val server = source.substringAfterLast('-')
        val label = SERVER_NAMES[server.lowercase(Locale.ROOT)] ?: server.replaceFirstChar { it.titlecase(Locale.ROOT) }
        val site = source.substringBeforeLast('-', "").removePrefix("asiaflix-").removePrefix("asiaflix")
        return if (site.isEmpty()) label else "$label ($site)"
    }

    private val playlistUtils get() = PlaylistUtils(client, siteHeaders)
    private val streamWishExtractor get() = StreamWishExtractor(client, siteHeaders)
    private val vidHideExtractor get() = VidHideExtractor(client, siteHeaders)
    private val vidMolyExtractor get() = VidMolyExtractor(client, headers)
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val videos = runCatching { extractorVideos(hoster.hosterUrl, hoster.internalData) }.getOrNull().orEmpty()
        return videos.ifEmpty { apiVideos(hoster.hosterUrl, hoster.internalData) }
            .distinctBy { it.videoUrl }
    }

    private suspend fun extractorVideos(url: String, source: String): List<Video> {
        val host = url.toHttpUrlOrNull()?.host ?: return emptyList()
        val server = source.substringAfterLast('-').lowercase(Locale.ROOT)

        return when {
            server == "vidmoly" || "vidmoly" in host -> vidMolyExtractor.videosFromUrl(url)

            server == "streamtape" || host.containsAny("streamtape", "watchadsontape") ->
                streamTapeExtractor.videosFromUrl(url, "StreamTape")

            server == "mixdrop" || host.containsAny("mixdrop", "mxdrop") -> mixDropExtractor.videosFromUrl(url)

            server == "streamwish" || host.containsAny("hglink", "hgcloud", "dwish", "streamwish", "cybervynx", "vibuxer") ->
                streamWishExtractor.videosFromUrl(url) { "StreamWish - $it" }

            server == "vidhide" || host.containsAny("minochinos", "callistanise", "dlions", "smoothpre", "vidhide") ->
                vidHideExtractor.videosFromUrl(url) { "VidHide - $it" }

            server.startsWith("dood") || host.containsAny("dood", "d000d", "do0od", "playmogo") ->
                doodExtractor.videosFromUrl(url)

            "dramavibe" in host -> dramaVibeVideos(url.toHttpUrl())

            else -> emptyList()
        }
    }

    // AsianCTV's player: the embed page asks player_source.php for the same video on a few CDNs
    private suspend fun dramaVibeVideos(embedUrl: HttpUrl): List<Video> {
        val episodeId = embedUrl.queryParameter("episode") ?: return emptyList()
        val origin = "${embedUrl.scheme}://${embedUrl.host}"
        val sourceHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", embedUrl.toString())
            .build()
        val result = client.get("$origin/player_source.php?episode=$episodeId", sourceHeaders)
            .parseAs<DramaVibeSourceDto>()

        val streamHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()
        return (listOfNotNull(result.src) + result.list).distinct().flatMapIndexed { index, playlist ->
            runCatching {
                playlistUtils.extractFromHls(
                    playlist,
                    referer = "$origin/",
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    videoNameGen = { quality -> "AsianCTV ${index + 1} - $quality" },
                )
            }.getOrDefault(emptyList())
        }
    }

    // the site's own resolver, which serves the stream through its proxy
    private suspend fun apiVideos(url: String, source: String): List<Video> = runCatching {
        val apiUrl = "$apiUrl/drama/get-stream-url".toHttpUrl().newBuilder()
            .addQueryParameter("value", Base64.encodeToString(url.toByteArray(), Base64.NO_WRAP))
            .addQueryParameter("server", source.lowercase(Locale.ROOT))
            .build()
        val result = streamApiClient.get(apiUrl, apiHeaders, CacheControl.FORCE_NETWORK).parseAs<StreamResultDto>()

        result.sources.filter { it.url.isNotBlank() }.flatMap { file ->
            if (file.isM3U8) {
                playlistUtils.extractFromHls(
                    file.url,
                    referer = "$baseUrl/",
                    masterHeaders = siteHeaders,
                    videoHeaders = siteHeaders,
                )
            } else {
                listOf(Video(videoUrl = file.url, videoTitle = "Video", headers = siteHeaders))
            }
        }
    }.getOrDefault(emptyList())

    private fun String.containsAny(vararg needles: String) = needles.any { it in this }

    companion object {
        private const val LIMIT = 20
        private const val STREAM_API_TIMEOUT = 20L
        private val ENTRY_CACHE = CacheControl.Builder().maxAge(5, TimeUnit.MINUTES).build()

        private val SERVER_NAMES = mapOf(
            "vidmoly" to "VidMoly",
            "streamtape" to "StreamTape",
            "mixdrop" to "MixDrop",
            "streamwish" to "StreamWish",
            "vidhide" to "VidHide",
            "doodstream" to "DoodStream",
            "asianctv" to "AsianCTV",
            "vidbasic" to "VidBasic",
            "vidhigh" to "VidHigh",
        )

        private val dateFormat by lazy { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT) }
        private val dateFormatNoMillis by lazy { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT) }
    }
}
