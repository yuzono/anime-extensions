package eu.kanade.tachiyomi.animeextension.es.legionanime

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.es.legionanime.extractors.JkanimeExtractor
import eu.kanade.tachiyomi.animeextension.es.legionanime.extractors.MediaFireExtractor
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
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class LegionAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    // The API has no web pages
    override val homePageUrl = "https://legionanime.xyz"

    private val preferences by getPreferencesLazy()

    private val apiHeaders by lazy {
        headersBuilder()
            .set("User-Agent", API_USER_AGENT)
            .set("json", JSON_STRING)
            .build()
    }

    private val apiBody by lazy { FormBody.Builder().add("apyki", API_KEY).build() }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(page, orderBy = ORDER_POPULAR)

    // =============================== Latest ===============================

    // Newest first alone lists upcoming titles, which have no episodes yet
    override suspend fun getLatestUpdates(page: Int): AnimesPage = animesPage(page, orderBy = ORDER_NEWEST, status = STATUS_AIRING)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = animesPage(
        page = page,
        orderBy = filters.firstInstanceOrNull<OrderByFilter>()?.toUriPart() ?: ORDER_POPULAR,
        status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart().orEmpty(),
        query = query.trim(),
        genres = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty(),
        excludedGenres = filters.firstInstanceOrNull<ExcludeGenreFilter>()?.toUriPart().orEmpty(),
        studio = filters.firstInstanceOrNull<StudioFilter>()?.toUriPart() ?: "0",
    )

    override fun getFilterList(): AnimeFilterList = getFilters()

    private suspend fun animesPage(
        page: Int,
        orderBy: String,
        status: String = "",
        query: String = "",
        genres: String = "",
        excludedGenres: String = "",
        studio: String = "0",
    ): AnimesPage {
        val url = "$baseUrl/v2/directories".toHttpUrl().newBuilder()
            .addQueryParameter("studio", studio)
            .addQueryParameter("not_genre", excludedGenres)
            .addQueryParameter("year", "")
            .addQueryParameter("orderBy", orderBy)
            .addQueryParameter("language", "")
            .addQueryParameter("type", "")
            .addQueryParameter("duration", "")
            .addQueryParameter("search", query)
            .addQueryParameter("letter", "0")
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("genre", genres)
            .addQueryParameter("season", "")
            .addQueryParameter("page", ((page - 1) * PAGE_SIZE).toString())
            .addQueryParameter("status", status)
            .build()

        val result = client.post(url, apiHeaders, apiBody).parseAs<ApiResponse>()
        if (result.success != 1) {
            // No results, or a blank message past the last page
            val message = result.response.stringOrNull.orEmpty()
            if (message.isBlank() || message.startsWith(NO_RESULTS)) return AnimesPage(emptyList(), false)
            throw Exception(message)
        }
        val animes = result.response.parseAs<List<AnimeDto>>()
        return AnimesPage(animes.map { it.toSAnime(baseUrl) }, animes.size == PAGE_SIZE)
    }

    // ====================== Anime Details & Episodes ======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val page = client.get(getAnimeUrl(anime), apiHeaders, CacheControl.FORCE_NETWORK)
            .parseAs<ApiResponse>().result().parseAs<AnimePageDto>()
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                page.anime.toSAnime().apply {
                    url = anime.url
                    // Only the listings have covers
                    thumbnail_url = anime.thumbnail_url
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) {
                val dateFormat = SimpleDateFormat("dd-MM-yyyy", Locale.ROOT)
                page.episodes.map { it.toSEpisode(baseUrl, dateFormat) }
            } else {
                episodes
            },
        )
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // The body is empty for episodes without any server
        val body = client.post(getEpisodeUrl(episode), apiHeaders, apiBody).bodyString().ifBlank { return emptyList() }
        return body.parseAs<ApiResponse>().result().parseAs<EpisodeLinksDto>().players
            // Clients the API doesn't trust get an unrelated YouTube video instead of the episode
            .filterNot { it.url.contains("youtube.com") || it.url.contains("youtu.be") }
            .map { Hoster(hosterUrl = it.url, hosterName = it.server) }
    }

    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val mediaFireExtractor by lazy { MediaFireExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val jkanimeExtractor by lazy { JkanimeExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val server = hoster.hosterName
        when {
            url.contains("streamwish") -> streamWishExtractor.videosFromUrl(url, prefix = "StreamWish")
            url.contains("mediafire") -> listOfNotNull(mediaFireExtractor.getVideoFromUrl(url, server))
            url.contains("streamtape") -> streamTapeExtractor.videosFromUrl(url, server)
            url.contains("jkanime") -> listOfNotNull(jkanimeExtractor.getDesuFromUrl(url))
            url.contains("/stream/amz.php?") -> {
                val videoUrl = jkanimeExtractor.amazonExtractor(url)
                if (videoUrl.isBlank()) emptyList() else listOf(Video(videoUrl = videoUrl, videoTitle = server))
            }
            url.contains("yourupload") -> yourUploadExtractor.videoFromUrl(url, headers)
            url.contains("mp4upload") -> mp4uploadExtractor.videosFromUrl(url, headers)
            url.contains("dood") -> listOfNotNull(doodExtractor.videoFromUrl(url))
            url.contains("ok.ru") -> okruExtractor.videosFromUrl(url)
            url.contains("uqload") -> uqloadExtractor.videosFromUrl(url)
            url.contains("flvvideo") && url.hasExtension(".m3u8", ".mp4") -> listOf(Video(videoUrl = url, videoTitle = "VideoFLV"))
            url.contains("cdnlat4animecen") && url.hasExtension(".class", ".m3u8", ".mp4") -> listOf(Video(videoUrl = url, videoTitle = "AnimeCen"))
            else -> emptyList()
        }
    }

    private fun String.hasExtension(vararg extensions: String) = startsWith("http") && extensions.any(::endsWith)

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferredVideo()
        return sortedByDescending {
            when {
                preferred.startsWith("Okru:") -> it.hosterUrl.contains("ok.ru")
                // Its videos are always titled "Desu", whatever the API calls the server
                preferred == "Desu" && it.hosterUrl.contains("jkanime") -> true
                else -> it.hosterName.contains(preferred, true)
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferredVideo()
        return sortedByDescending { it.videoTitle.contains(preferred, true) }
    }

    private fun preferredVideo() = preferences.getString(PREF_VIDEO_KEY, PREF_VIDEO_DEFAULT)!!

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_VIDEO_KEY
            title = "Preferred quality"
            entries = VIDEO_LIST
            entryValues = VIDEO_LIST
            setDefaultValue(PREF_VIDEO_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================== Utilities =============================

    private fun ApiResponse.result(): JsonElement {
        if (success != 1) throw Exception(response.stringOrNull?.ifBlank { null } ?: "Empty response")
        return response
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val NO_RESULTS = "No se encontraron resultados"

        private const val PREF_VIDEO_KEY = "preferred_quality"
        private const val PREF_VIDEO_DEFAULT = "Desu"
        private val VIDEO_LIST = arrayOf(
            "Okru:1080p", "Okru:720p", "Okru:480p", "Okru:360p", "Okru:240p",
            "Xtreme S", "Nozomi", "Desu", "F1S-TAPE", "F1NIX", // Servers without a resolution
        )

        private const val API_USER_AGENT = "android l3gi0n4N1mE %E6%9C%AC%E7%89%A9"
        private const val API_KEY = "pM7VYr2bBG2plWQp"

        // Device information of the official app, which the API requires on every call
        private const val JSON_STRING = "{\"mob3\":\"wj2fea7esGZ44ef\",\"mob\":\"ca-app-pub-8704883736496335~2640452466\",\"mob2\":\"ca-app-pub-8704883736496335/7509635763\",\"laltx\":\"ca-app-pub-7457591504273346/96408526573970637unleinunleba\",\"language\":\"es\",\"isDeb\":false,\"mobx\":\"ca-app-pub-7457591504273346~4714978974\",\"loadLvl\":1,\"code_name\":\"emu64xa\",\"vcode\":\"2.0.2.6\",\"platform\":\"13\",\"lalt\":\"ca-app-pub-8704883736496335/71217888083970637unleinunleba\",\"kind_device\":\"0\",\"manufacturer\":\"Google\",\"som\":\"android\",\"device_name\":\"Sdk_gphone64_x86_64\",\"player_id\":\"50dfea02-9f24-4116-902b-a726146da421\",\"mobf\":\"ca-app-pub-8704883736496335/2195575817\",\"ipv6\":\"FE80::6898:34FF:FE32:E13E\",\"root\":\"0\",\"eth\":\"02:00:00:00:00:00\",\"tel\":\"XXX-XXX-XXX\",\"UUID\":\"00000000-0001-a657-0001-aad30001b11d\",\"yek\":\"bqUgI4l339bqQbnz\",\"moned\":false,\"lvl_sign\":1,\"mobfx\":\"ca-app-pub-7457591504273346/1377852271\",\"device_id\":\"\",\"orp\":false,\"modelo\":\"sdk_gphone64_x86_64\",\"market_name\":\"Sdk_gphone64_x86_64\",\"token\":\"es\",\"isSign\":true,\"malt\":\"ca-app-pub-8704883736496335/7121788808\",\"maltx\":\"ca-app-pub-7457591504273346/9640852657\",\"api_lvl\":\"33\",\"package_version\":\"50\",\"kind_release\":0,\"ipLocal\":\"10.0.2.15\",\"mob2x\":\"ca-app-pub-7457591504273346/9640852657\",\"wlan\":\"02:00:00:00:00:00\",\"inmo\":\"a3c41c881e7f4bc982db32a889eb9e57\",\"inst\":\"\",\"package_name\":\"aplicaciones.paleta.legionanimefull\",\"androidID\":\"b70a95e4fda18f3c\"}"
    }
}
