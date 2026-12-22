package eu.kanade.tachiyomi.animeextension.es.mhdflix

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.es.mhdflix.extractors.VimeosExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

@Source
abstract class MhdFlix :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override val streamInterceptors = listOf(VimeosExtractor.Stream)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalogPage(page, sort = SORT_POPULAR)

    /**
     * The catalogue leaves anime and doramas out unless their category is asked for, so each of the
     * three is requested on its own.
     */
    private suspend fun catalogPage(
        page: Int,
        sort: String?,
        category: String? = null,
        type: String? = null,
        genre: String? = null,
        year: String? = null,
    ): AnimesPage {
        val sections = (if (category == null) SECTIONS else listOf(category)).parallelMap { section ->
            val url = "$API_URL/media".toHttpUrl().newBuilder().apply {
                addQueryParameter("type", type ?: "all")
                addQueryParameter("page", page.toString())
                addQueryParameter("limit", PAGE_SIZE.toString())
                // Several categories only match the entries that have all of them
                listOfNotNull(section, genre).takeIf { it.isNotEmpty() }
                    ?.let { addQueryParameter("category", it.joinToString(",")) }
                year?.let { addQueryParameter("year", it) }
                sort?.let { addQueryParameter("sort", it) }
            }.build()
            client.get(url).parseAs<ListResponse<MediaDto>>()
        }
        val animes = (0 until sections.maxOf { it.data.size })
            .flatMap { index -> sections.mapNotNull { it.data.getOrNull(index) } }
            .distinctBy { it.idMedia }
            .map { it.toSAnime() }
        return AnimesPage(animes, sections.any { page < it.totalPage })
    }

    // =============================== Latest ===============================

    // The endpoint has a single page, and its entries only carry the episode's still
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val animes = client.get("$API_URL/serie/episode/last?page=1")
            .parseAs<ListResponse<LatestEpisodeDto>>().data
            .distinctBy { it.idSerie }
            .parallelMap { episode ->
                try {
                    val response = client.get("$API_URL/media/${episode.idSerie}", ensureSuccess = false)
                    if (response.isSuccessful) {
                        response.parseAs<DataResponse<MediaDto>>().data.toSAnime()
                    } else {
                        response.close()
                        episode.toSAnime()
                    }
                } catch (_: IOException) {
                    episode.toSAnime()
                }
            }
        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filterList = filters.ifEmpty { getFilterList() }
        val category = filterList.firstInstanceOrNull<CategoryFilter>()?.value
        val type = filterList.firstInstanceOrNull<TypeFilter>()?.value
        val genre = filterList.firstInstanceOrNull<GenreFilter>()?.value
        val year = filterList.firstInstanceOrNull<YearFilter>()?.value

        if (query.isBlank()) {
            val sort = filterList.firstInstanceOrNull<SortFilter>()?.value
            return catalogPage(page, sort, category, type, genre, year)
        }

        val body = SearchRequest(
            query = query.trim(),
            page = page,
            limit = PAGE_SIZE,
            type = type,
            // Only one is accepted, a list turns the filter off
            genre = genre ?: category,
            year = year?.toInt(),
        ).toJsonRequestBody()
        val result = client.post("$API_URL/search/query", body).parseAs<ListResponse<MediaDto>>()
        if (result.status != 200) throw Exception(result.message)
        return AnimesPage(result.data.map { it.toSAnime() }, page < result.totalPage)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    // =========================== Anime Details ============================

    // The site answers 404 to a series without a slug, but takes any
    override fun getAnimeUrl(anime: SAnime): String {
        val (type, id) = anime.url.typeAndId()
        return if (type == TYPE_MOVIE) "$baseUrl/movies/$id" else "$baseUrl/tvs/$id/ver"
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val details = async { if (fetchDetails) fetchDetails(anime) else anime }
        val episodeList = async { if (fetchEpisodes) fetchEpisodes(anime) else episodes }
        SAnimeUpdate(details.await(), episodeList.await())
    }

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val (_, id) = anime.url.typeAndId()
        return client.get("$API_URL/media/$id", CacheControl.FORCE_NETWORK)
            .parseAs<DataResponse<MediaDto>>().data
            .toSAnimeDetails()
            .apply { url = anime.url }
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(getAnimeUrl(anime))
            .extractNextJs<SimilarsDto> { it is JsonObject && "similars" in it }
            ?.similars.orEmpty()
            .map { it.toSAnime() }
        return if (animes.isEmpty()) emptyList() else listOf(Related("Similares", animes))
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val (type, id) = anime.url.typeAndId()
        if (type == TYPE_MOVIE) {
            return client.get("$API_URL/media/$id").parseAs<DataResponse<MediaDto>>().data.toMovieEpisodes()
        }

        return client.get("$API_URL/serie/$id/seasons", CacheControl.FORCE_NETWORK)
            .parseAs<ListResponse<SeasonDto>>().data
            .sortedBy { it.num }
            .parallelFlatMap { season -> fetchSeason(season).map { season.num to it } }
            .mapIndexed { index, (season, episode) -> episode.toSEpisode(season, index + 1) }
            .reversed()
    }

    private suspend fun fetchSeason(season: SeasonDto): List<EpisodeDto> {
        val firstPage = seasonPage(season, 1)
        val otherPages = (2..firstPage.totalPage).toList().parallelFlatMap { seasonPage(season, it).data }
        return (firstPage.data + otherPages).sortedBy { it.number }
    }

    private suspend fun seasonPage(season: SeasonDto, page: Int) = client
        .get("$API_URL/serie/episodes/${season.id}/$page", CacheControl.FORCE_NETWORK)
        .parseAs<ListResponse<EpisodeDto>>()

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (type, id) = episode.url.typeAndId()
        return if (type == TYPE_MOVIE) "$baseUrl/movies/$id" else "$baseUrl/tvs/episode/$id"
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (type, id) = episode.url.typeAndId()
        val names = mutableMapOf<String, Int>()
        return client.get("$API_URL/links/$type/$id", CacheControl.FORCE_NETWORK)
            .parseAs<ListResponse<LinkDto>>().data
            .mapNotNull { link ->
                val url = link.link?.trim() ?: return@mapNotNull null
                val server = Server.fromUrl(url) ?: return@mapNotNull null
                val language = languageTag(link.language?.name.orEmpty())
                val quality = link.quality?.name?.takeIf(String::isNotBlank)
                Hoster(
                    hosterUrl = url,
                    hosterName = listOfNotNull(language, server.label, quality?.let { "($it)" }).joinToString(" "),
                    internalData = language.orEmpty(),
                )
            }
            .distinctBy { it.hosterUrl }
            .sortHosters()
            // Many links of older entries are dead, so a few servers are tried at once
            .mapIndexed { index, hoster ->
                val count = (names[hoster.hosterName] ?: 0) + 1
                names[hoster.hosterName] = count
                Hoster(
                    hosterUrl = hoster.hosterUrl,
                    hosterName = if (count > 1) "${hoster.hosterName} #$count" else hoster.hosterName,
                    internalData = if (index == 0) hoster.internalData + FIRST_CHOICE else hoster.internalData,
                    lazy = index >= EAGER_HOSTERS,
                )
            }
    }

    private fun languageTag(language: String): String? = when {
        language.isBlank() -> null
        language.startsWith("Latino", true) -> LATINO
        language.startsWith("Castellano", true) -> CASTELLANO
        language.equals("VOSE", true) -> VOSE
        language.equals("Sub lat", true) || language.equals("SUB", true) -> SUBTITLED
        else -> "[${language.uppercase()}]"
    }

    // The most reliable ones first: that is the order they are offered in after the preferred one
    private enum class Server(val label: String, vararg val hosts: String) {
        VIMEOS("Vimeos", "vimeos"),
        DROPSTREAM("Dr0pstream", "dr0pstream"),
        SUPERPLAYER("SuperPlayer", "superplayer"),
        MIXDROP("MixDrop", "mixdrop", "mxdrop"),
        VIDHIDE("VidHide", "vidhide", "vidhigh", "morencius", "minochinos", "ryderjet", "playerwish", "filelions", "fviplions"),
        VIDARA("Vidara", "vidara"),
        DOODSTREAM("Doodstream", "dood", "do0od", "d0000d", "playmogo", "myvidplay", "my3cloud"),
        OKRU("Okru", "ok.ru"),
        MP4UPLOAD("Mp4Upload", "mp4upload"),
        YOURUPLOAD("YourUpload", "yourupload"),
        FILEMOON("Filemoon", "filemoon", "byse"),
        STREAMWISH("StreamWish", "hglink", "hgcloud", "streamwish", "embedwish", "flaswish", "sfastwish", "jodwish"),
        VOE("Voe", "voe."),
        UQLOAD("Uqload", "uqload"),
        STREAMTAPE("StreamTape", "streamtape"),
        LULU("Lulu", "lulu"),
        ;

        companion object {
            fun fromUrl(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                return entries.firstOrNull { server -> server.hosts.any { it in host } }
            }
        }
    }

    // The app waits for all the servers loaded at once, so a dead one must not hold up the others for long
    private val hosterClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val doodExtractor by lazy { DoodExtractor(hosterClient) }
    private val filemoonExtractor by lazy { FilemoonExtractor(hosterClient) }
    private val luluExtractor by lazy { LuluExtractor(hosterClient, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(hosterClient) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(hosterClient) }
    private val okruExtractor by lazy { OkruExtractor(hosterClient) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(hosterClient) }
    private val streamWishExtractor by lazy { StreamWishExtractor(hosterClient, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(hosterClient) }
    private val vidaraExtractor by lazy { VidaraExtractor(hosterClient, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(hosterClient, headers) }
    private val vimeosExtractor by lazy { VimeosExtractor(hosterClient, headers) }
    private val voeExtractor by lazy { VoeExtractor(hosterClient, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(hosterClient) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val server = Server.fromUrl(url) ?: return@withContext emptyList()
        val videos = when (server) {
            Server.VIMEOS -> vimeosExtractor.videosFromUrl(url, "$baseUrl/") { "${server.label} - $it" }

            Server.DROPSTREAM, Server.SUPERPLAYER, Server.VIDHIDE ->
                vidHideExtractor.videosFromUrl(url) { "${server.label} - $it" }.map { video ->
                    // The player's own subtitle search is listed as a track too
                    video.copy(subtitleTracks = video.subtitleTracks.filterNot { it.url.endsWith("/_search.vtt") })
                }

            Server.VOE -> voeExtractor.videosFromUrl(url)

            // Byse only plays from its embed page
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.replace("/d/", "/e/"), headers = headers)

            Server.VIDARA -> vidaraExtractor.videosFromUrl(url)

            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)

            Server.MIXDROP -> mixDropExtractor.videosFromUrl(url)

            Server.DOODSTREAM -> doodExtractor.videosFromUrl(url)

            Server.UQLOAD -> uqloadExtractor.videosFromUrl(url)

            Server.OKRU -> okruExtractor.videosFromUrl(url)

            Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers)

            Server.YOURUPLOAD -> yourUploadExtractor.videoFromUrl(url, headers)

            Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url)

            Server.LULU -> luluExtractor.videosFromUrl(url, "")
        }

        // A preferred video plays right away, without waiting for the other servers
        if (hoster.internalData.endsWith(FIRST_CHOICE)) {
            videos.sortVideos().mapIndexed { index, video -> video.copy(preferred = index == 0) }
        } else {
            videos
        }
    }

    /**
     * VidHide's newer player serves fMP4 HLS with separate audio, which the app's FFmpeg can't resume
     * after a seek, so it is played as DASH.
     */
    override suspend fun fetchResolvedVideo(video: Video): Video? {
        val audioUrl = video.audioTracks.firstOrNull()?.url
        if (video.initialized || audioUrl == null) return video
        val videoHeaders = video.headers ?: headers
        if ("#EXT-X-MAP:" !in client.get(video.videoUrl, videoHeaders).bodyString()) return video
        return video.copy(
            videoUrl = HlsDashServer.register(client, videoHeaders, video.videoUrl, audioUrl),
            audioTracks = emptyList(),
            initialized = true,
        )
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.language == language }
                // Both are the original audio with Spanish subtitles
                .thenByDescending { language in SUBTITLED_TAGS && it.language in SUBTITLED_TAGS }
                .thenByDescending { Server.fromUrl(it.hosterUrl)?.label == server }
                .thenBy { Server.fromUrl(it.hosterUrl) },
        )
    }

    private val Hoster.language get() = internalData.removeSuffix(FIRST_CHOICE)

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { "${quality}p" in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_VALUES
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST.map { "${it}p" }.toTypedArray()
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    /** Splits a stored "tv/123", "movie/123" or "episode/123" url. */
    private fun String.typeAndId(): Pair<String, String> {
        val path = trim('/')
        return path.substringBefore('/') to path.substringAfterLast('/')
    }

    companion object {
        private const val API_URL = "https://core.mhdflix.com/api"
        private const val PAGE_SIZE = 20
        private const val EAGER_HOSTERS = 5
        private const val FIRST_CHOICE = "#first"
        private val SECTIONS = listOf(null, "anime", "dorama")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private const val LATINO = "[LAT]"
        private const val CASTELLANO = "[CAST]"
        private const val SUBTITLED = "[SUB]"
        private const val VOSE = "[VOSE]"
        private val SUBTITLED_TAGS = setOf(SUBTITLED, VOSE)

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = LATINO
        private val LANGUAGE_LIST = arrayOf("Latino", "Castellano", "Subtitulado", "VOSE")
        private val LANGUAGE_VALUES = arrayOf(LATINO, CASTELLANO, SUBTITLED, VOSE)

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vimeos"
        private val SERVER_LIST = Server.entries.map { it.label }.toTypedArray()
    }
}
