package eu.kanade.tachiyomi.animeextension.en.animotvslash

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.megaplayextractor.MegaPlayExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.model.Related
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.io.InterruptedIOException

@Source
abstract class Animotvslash : AnimeStream() {

    // The site answers 429 to bursts
    override fun OkHttpClient.Builder.configureClient() = rateLimit(3) { it.host == baseUrl.toHttpUrl().host }

    // Some of its playlists answer 403 to the Range header the player always sends
    override val streamInterceptors = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = url.host == STREAM_HOST
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val response = chain.proceed(request)
                if (response.code != 403 || request.header("Range") == null) return response
                response.close()
                return chain.proceed(request.newBuilder().removeHeader("Range").build())
            }
        },
    )

    // The page number in the query is ignored
    override val animeListUrl get() = "$baseUrl/anime"

    private fun listUrl(page: Int, block: HttpUrl.Builder.() -> Unit): String = "$animeListUrl/".toHttpUrl().newBuilder()
        .apply { if (page > 1) addPathSegments("page/$page/") }
        .apply(block)
        .build()
        .toString()

    // ============================== Popular ===============================

    override fun popularAnimeUrl(page: Int) = listUrl(page) { addQueryParameter("order", "popular") }

    // =============================== Latest ===============================

    override fun latestUpdatesUrl(page: Int) = listUrl(page) { addQueryParameter("order", "update") }

    // =============================== Search ===============================

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList) = listUrl(page) {
        if (query.isNotBlank()) addQueryParameter("s", query.trim())
        addFilters(filters)
    }

    override fun searchAnimeNextPageSelector() = ".pagination a.next"

    override fun animesPageParse(
        document: Document,
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ): AnimesPage {
        if (siteFilters == null) siteFilters = runCatching { SiteFilters.from(document) }.getOrNull()
        return super.animesPageParse(document, selector, nextPageSelector, fromElement)
    }

    override fun searchAnimeByPathParse(document: Document): AnimesPage {
        if (document.selectFirst(animeDetailsSelector) != null) return super.searchAnimeByPathParse(document)

        // An episode, which links to its series
        val series = document.selectFirst("nav.aep-crumb a[href*=/anime/]") ?: throw Exception("Unsupported url")
        val anime = SAnime.create().apply {
            setUrlWithoutDomain(series.absUrl("href"))
            title = series.text()
            thumbnail_url = document.selectFirst("a.aep-info-poster img")?.getImageUrl()
        }
        return AnimesPage(listOf(anime), false)
    }

    // ============================== Filters ===============================

    // The theme's own don't match the site's filter form
    override val fetchFilters = false

    @Volatile
    private var siteFilters: SiteFilters? = null

    override fun getFilterList() = filterList(siteFilters)

    // =========================== Anime Details ============================

    override val animeDetailsSelector = "div.info-content"

    override fun animeDetailsParse(document: Document): SAnime = super.animeDetailsParse(document).apply {
        val infos = document.select("$animeDetailsSelector div.spe > span")
        fun names(label: String) = infos.firstOrNull { it.selectFirst("b")?.text() == "$label:" }
            ?.select("a")?.eachText()?.joinToString()?.ifEmpty { null }

        author = names("Studio")
        artist = names("Director")

        val score = document.selectFirst("div.rating meta[itemprop=ratingValue]")?.attr("content")
            ?.toFloatOrNull()?.takeIf { it > 0 }
            ?.let { "Score: ★ $it" }
        val synopsis = document.selectFirst("div.ts-syn-full") ?: document.selectFirst("div.ts-syn-body")
        val details = buildList {
            document.selectFirst(animeAltNameSelector)?.text()?.ifEmpty { null }?.let { add("$animeAltNamePrefix$it") }
            infos.eachText().filterTo(this) { info -> HIDDEN_INFOS.none(info::startsWith) }
        }
        description = listOfNotNull(
            score.takeIf { scorePosition == "top" },
            synopsis?.paragraphs(),
            details.joinToString("\n"),
            score.takeIf { scorePosition == "bottom" },
        ).filter(String::isNotEmpty).joinToString("\n\n")
    }

    private fun Element.paragraphs() = select("p").eachText().joinToString("\n\n").ifEmpty { text() }

    override fun parseStatus(statusString: String?): Int = when (statusString?.lowercase()) {
        "hiatus" -> SAnime.ON_HIATUS
        else -> super.parseStatus(statusString)
    }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        val seasons = document.select("ul.ts-related-list li > a").map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.selectFirst(".ts-rel-title")!!.text()
                thumbnail_url = element.selectFirst("img")?.getImageUrl()
            }
        }
        val recommended = document.select(searchAnimeSelector()).map(::searchAnimeFromElement)
        // Without other seasons the site lists suggestions there, under another title
        val seasonsTitle = document.selectFirst("div.ts-related-sidebar .ts-rel-head h3")?.text() ?: "Related"
        return listOf(Related(seasonsTitle, seasons), Related("Recommended", recommended))
            .filter { it.animes.isNotEmpty() }
    }

    // ============================== Episodes ==============================

    override fun episodeListSelector() = "ul#ts-ep-list > li > a"

    override fun getEpisodeName(element: Element, epNum: String): String {
        val name = super.getEpisodeName(element, epNum)
        // Untitled episodes repeat the number, or for movies the series' title and the number
        val title = element.selectFirst(".epl-title")?.text().orEmpty()
        return if (title.isEmpty() || title.endsWith(name, ignoreCase = true)) name else "$name: $title"
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet())!!
        val excludedAudios = preferences.getStringSet(PREF_EXCLUDE_AUDIO_KEY, emptySet())!!

        return document.select(videoListSelector())
            .mapNotNull(::embedFromOption)
            .filter { it.server.label !in excludedServers && it.audio.value !in excludedAudios }
            .sortedWith(
                compareByDescending<Embed> { it.audio.value == preferredAudio }
                    .thenByDescending { it.server.label == preferredServer },
            )
            // Only the preferred few load before the player opens
            .mapIndexed { index, embed ->
                Hoster(
                    hosterUrl = embed.url,
                    hosterName = "${embed.audio.label} - ${embed.server.label}",
                    internalData = embed.server.name,
                    lazy = index >= EAGER_HOSTERS,
                )
            }
    }

    private class Embed(val server: Server, val audio: Audio, val url: String)

    /** An option's value is the server's iframe in base64, its text "Sub - Moon" or just "Moon". */
    private fun embedFromOption(option: Element): Embed? {
        val html = runCatching { String(Base64.decode(option.attr("value"), Base64.DEFAULT)) }.getOrNull() ?: return null
        val url = Jsoup.parseBodyFragment(html, baseUrl).selectFirst("iframe")?.absUrl("src")
            ?.takeIf { it.toHttpUrlOrNull() != null }
            ?: return null

        val text = option.text()
        val name = text.substringAfter('-').trim()
        val audio = Audio.entries.firstOrNull { it.label.equals(text.substringBefore('-').trim(), ignoreCase = true) }
        val server = Server.of(if (audio == null) text else name, url) ?: return null
        return Embed(server, audio ?: Audio.SUB, url)
    }

    // Already in order
    override fun List<Hoster>.sortHosters(): List<Hoster> = this

    // =============================== Videos ===============================

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val megaPlayExtractor by lazy { MegaPlayExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }

    // Most of the extractors make blocking calls
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.valueOf(hoster.internalData)) {
            Server.ANIMO_H, Server.ANIMO_M, Server.ANIMO_D -> sitePlayerVideos(url)
            Server.ANIMO_P -> animoPlayerVideos(url.toHttpUrl())
            Server.ANIMO -> animoWatchVideos(url.toHttpUrl())
            Server.MOON -> filemoonExtractor.videosFromUrl(url, prefix = "", headers = headers)
            Server.VIDHIDE -> {
                // The embed host's own copy is dead: its segments are bare images
                val deadCopy = "https://${url.toHttpUrl().host}/stream/"
                vidHideExtractor.videosFromUrl(url, keepUrl = { !it.startsWith(deadCopy) }) { it }
            }
            Server.VIDARA -> vidaraExtractor.videosFromUrl(url) { it }
            Server.HYDRAX -> abyssExtractor.videosFromUrl(url)
            Server.MOLY -> vidMolyExtractor.videosFromUrl(url)
            Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers)
            Server.WISH -> streamWishExtractor.videosFromUrl(url) { it }
            Server.MEGAPLAY -> megaPlayExtractor.videosFromUrl(url, headers, "$baseUrl/") { it }
        }
    }

    /** The players on the site itself, which keep their settings in a `CFG` object. */
    private suspend fun sitePlayerVideos(url: String): List<Video> {
        val page = client.get(url, refererHeaders("$baseUrl/")).bodyString()
        fun setting(name: String) = Regex("""\b$name\s*:\s*("(?:[^"\\]|\\.)*")""").find(page)
            ?.groupValues?.get(1)?.parseAs<String>()?.ifEmpty { null }

        val sources = SOURCES_REGEX.find(page)?.groupValues?.get(1)?.parseAs<List<SourceDto>>()
            ?: listOfNotNull(setting("src")?.let { SourceDto(it) })
        val tracks = listOfNotNull(setting("ccUrl")?.let { Track(it, setting("ccLabel") ?: "English") })
        val timestamps = skipTimestamps(setting("skipOpening"), setting("skipEnding"))

        return sources.parallelCatchingFlatMap { source ->
            streamVideos(source.src, ANIMO_PLAYER, tracks, timestamps) { source.label?.ifEmpty { null } ?: it }
        }
    }

    /** `/e/<id>`, or the episode itself as base64 in the url's fragment. */
    private suspend fun animoPlayerVideos(url: HttpUrl): List<Video> {
        val player = url.fragment?.takeIf(String::isNotEmpty)
            ?.let { String(Base64.decode(it.replace('+', '-').replace('/', '_'), Base64.URL_SAFE)).parseAs<PlayerDto>() }
            ?: client.get(url.resolve("/v/${url.pathSegments[1]}.json")!!, refererHeaders(url.toString())).parseAs<PlayerDto>()

        val streams = player.streams
        return streams.withIndex().parallelCatchingFlatMap { (index, stream) ->
            streamVideos(stream, ANIMO_PLAYER, player.tracks, player.timestamps) { quality ->
                if (streams.size > 1) "Stream ${index + 1} - $quality" else quality
            }
        }
    }

    /** `/watch/<AniList id>/<episode>?lang=sub`, which merges the streams of several other sites. */
    private suspend fun animoWatchVideos(url: HttpUrl): List<Video> {
        val (_, anilistId, episode) = url.pathSegments
        val apiUrl = url.newBuilder()
            .encodedPath("/api/stream/sources/kumo")
            .query(null)
            .addQueryParameter("anilistId", anilistId)
            .addQueryParameter("episode", episode)
            .addQueryParameter("lang", url.queryParameter("lang") ?: "sub")
            .build()

        return client.get(apiUrl, refererHeaders(url.toString())).parseAs<StreamsDto>().sources
            .parallelCatchingFlatMap { stream ->
                streamVideos(stream.url, ANIMO_WATCH, stream.tracks, stream.timestamps, stream.isHls) { "${stream.name} - $it" }
            }
    }

    private fun refererHeaders(referer: String): Headers = headers.newBuilder().set("Referer", referer).build()

    private suspend fun streamVideos(
        url: String,
        referer: String,
        tracks: List<Track>,
        timestamps: List<TimeStamp>,
        isHls: Boolean = url.toHttpUrl().encodedPath.endsWith(".m3u8"),
        nameGen: (String) -> String,
    ): List<Video> {
        val streamHeaders = refererHeaders(referer)
        if (!isHls) {
            val quality = MP4_QUALITY_REGEX.find(url)?.groupValues?.get(1) ?: "Video"
            return listOf(
                Video(
                    videoUrl = url,
                    videoTitle = nameGen(quality),
                    headers = streamHeaders,
                    subtitleTracks = tracks,
                    timestamps = timestamps,
                ),
            )
        }

        val videos = playlistUtils.extractFromHls(url, referer, videoNameGen = nameGen, subtitleList = tracks)
            .map { it.copy(timestamps = timestamps) }
        // The variants are alike, so the first one that answers tells the format of all. None does for
        // a removed video, whose error page is listed as a variant too
        val (firstPlayable, playlist) = videos.withIndex().firstNotNullOfOrNull { (index, video) ->
            try {
                client.get(video.videoUrl, streamHeaders, ensureSuccess = false)
                    .use { if (it.isSuccessful) it.body.string() else null }
                    ?.takeIf { it.startsWith("#EXTM3U") }
                    ?.let { index to it }
            } catch (e: IOException) {
                // After a timeout the other variants would only time out too
                if (e is InterruptedIOException) throw e
                null
            }
        } ?: return emptyList()
        val playable = videos.drop(firstPlayable)
        return if ("#EXT-X-MAP:" in playlist) playable.map { it.asDash(streamHeaders) } else playable
    }

    /** The app's FFmpeg can't resume fMP4 HLS after a seek, so it's played as DASH. */
    private fun Video.asDash(streamHeaders: Headers) = copy(
        videoUrl = HlsDashServer.register(client, streamHeaders, videoUrl, audioTracks),
        audioTracks = emptyList(),
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferences.qualityPref
        return sortedWith(
            compareByDescending<Video> { preferred in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toInt() ?: 0 },
        )
    }

    // ============================== Settings ==============================

    override val prefQualityKey = "pref_quality"
    override val prefQualityDefault = "1080p"
    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p")

    private val preferredServer get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
    private val preferredAudio get() = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT)!!
    private val scorePosition get() = preferences.getString(PREF_SCORE_POSITION_KEY, PREF_SCORE_POSITION_DEFAULT)!!

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val servers = Server.entries.map { it.label }
        val audios = Audio.entries.map { it.label }
        val audioValues = Audio.entries.map { it.value }

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = listOf("Auto") + servers,
            entryValues = listOf(PREF_SERVER_DEFAULT) + servers,
        )
        super.setupPreferenceScreen(screen)
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = PREF_AUDIO_DEFAULT,
            title = "Preferred audio/subtitle type",
            summary = "%s",
            entries = audios,
            entryValues = audioValues,
        )
        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            default = PREF_SCORE_POSITION_DEFAULT,
            title = "Score display position",
            summary = "%s",
            entries = listOf("Top of description", "Bottom of description", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            default = emptySet(),
            title = "Exclude servers",
            summary = "Servers to hide from the stream options",
            entries = servers,
            entryValues = servers,
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_AUDIO_KEY,
            default = emptySet(),
            title = "Exclude audio/subtitle types",
            summary = "Types to hide from the stream options",
            entries = audios,
            entryValues = audioValues,
        )
    }

    companion object {
        private const val STREAM_HOST = "stream.animotvslash.ru"
        private const val ANIMO_WATCH = "https://animotvslash.ru/"
        private const val ANIMO_PLAYER = "https://player.animotv.ru/"

        private const val EAGER_HOSTERS = 4

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "auto"
        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "SUB"
        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_SCORE_POSITION_DEFAULT = "top"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val PREF_EXCLUDE_AUDIO_KEY = "pref_exclude_audio"

        /** Shown elsewhere, or about the site's page. */
        private val HIDDEN_INFOS = listOf("Status:", "Studio:", "Director:", "Released on:", "Updated on:")

        // sources : [{"src":"https:\/\/...","type":"video\/mp4","label":"480p"}]
        private val SOURCES_REGEX = Regex("""\bsources\s*:\s*(\[\{"src".*?\}\])""")
        private val MP4_QUALITY_REGEX = Regex("""(\d{3,4}p)\.mp4""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
    }
}
