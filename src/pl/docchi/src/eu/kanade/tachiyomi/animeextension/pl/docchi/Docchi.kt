package eu.kanade.tachiyomi.animeextension.pl.docchi

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.cdaextractor.CdaExtractor
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.lycorisextractor.LycorisExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.sibnetextractor.SibnetExtractor
import aniyomi.lib.streamupextractor.StreamupExtractor
import aniyomi.lib.vkextractor.VkExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Docchi :
    AniSource(),
    ConfigurableAnimeSource {

    private val baseApiUrl = "https://api.docchi.pl"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    private fun popularRequest(page: Int) = GET("$baseApiUrl/v1/series/list?limit=20&before=${(page - 1) * 20}")

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val animeArray = response.parseAs<List<ApiList>>()
        val entries = animeArray.map { animeDetail ->
            SAnime.create().apply {
                title = animeDetail.title
                thumbnail_url = animeDetail.cover
                setUrlWithoutDomain("$baseUrl${if (animeDetail.adult_content) "/hentai/" else "/production/as/"}${animeDetail.slug}")
            }
        }
        val hasNextPage = animeArray.isNotEmpty()

        return AnimesPage(entries, hasNextPage)
    }

    // =============================== Latest ===============================

    private fun latestRequest(page: Int): Request = GET("$baseApiUrl/v1/series/list?limit=20&before=${(page - 1) * 20}&sort=DESC")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestParse(response: Response): AnimesPage = popularParse(response)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request = GET("$baseApiUrl/v1/series/related/$query")

    private fun searchParse(response: Response): AnimesPage {
        val animeArray = response.parseAs<List<ApiSearch>>()
        val entries = animeArray.map { animeDetail ->
            SAnime.create().apply {
                title = animeDetail.title
                thumbnail_url = animeDetail.cover
                setUrlWithoutDomain("$baseUrl${if (animeDetail.adult_content) "/hentai/" else "/production/as/"}${animeDetail.slug}")
            }
        }
        return AnimesPage(entries, false)
    }
    // ============================== Episodes ==============================

    private fun episodeRequest(anime: SAnime): Request = GET("$baseApiUrl/v1/episodes/count/${anime.url.substringAfterLast("/")}")

    private fun episodesParse(response: Response): List<SEpisode> {
        val episodeList = response.parseAs<List<EpisodeList>>()
        return episodeList.map { episode ->
            SEpisode.create().apply {
                name = "${episode.anime_episode_number.toInt()} Odcinek"
                url = "$baseUrl/production/as/${episode.anime_id}/${episode.anime_episode_number}"
                episode_number = episode.anime_episode_number
                date_upload = dateFormat.tryParse(episode.created_at)
            }
        }.reversed()
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            updatedAnime = detailsParse(anime).apply { url = anime.url }
        }
        if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun detailsParse(anime: SAnime): SAnime {
        val slug = anime.url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val animeDetail = client.get("$baseApiUrl/v1/series/find/$slug").parseAs<ApiDetail>()

        return SAnime.create().apply {
            title = animeDetail.title
            description = animeDetail.description
            thumbnail_url = animeDetail.cover
            genre = animeDetail.genres.joinToString(", ")
        }
    }

    // ============================ Video Links =============================

    private fun hosterRequest(episode: SEpisode): Request = GET(
        "$baseApiUrl/v1/episodes/find/${
            episode.url.substringBeforeLast("/").substringAfterLast("/")
        }/${episode.episode_number}",
    )

    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val cdaExtractor by lazy { CdaExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val sibnetExtractor by lazy { SibnetExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val lycorisExtractor by lazy { LycorisExtractor(client, headers) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val googledriveExtractor by lazy { GoogleDriveExtractor(client, headers) }
    private val streamupExtractor by lazy { StreamupExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(hosterRequest(episode)).awaitSuccess().use(::hostersParse)

    private fun hostersParse(response: Response): List<Hoster> {
        val videolist = response.parseAs<List<VideoList>>()
        return videolist.mapNotNull { player ->
            val sub = player.translator_title.uppercase()

            val prefix = if (player.isInverted) {
                "[Odwrócone Kolory] $sub - "
            } else {
                "$sub - "
            }

            val playerName = player.player_hosting.lowercase()

            if (playerName !in listOf(
                    "vk",
                    "cda",
                    "mp4upload",
                    "sibnet",
                    "dailymotion",
                    "dood",
                    "lycoris.cafe",
                    "lulustream",
                    "gdrive",
                    "google drive",
                    "streamup",
                    "filemoon",
                    "byse",
                    "mega",
                )
            ) {
                return@mapNotNull null
            }

            Hoster(
                hosterUrl = player.player,
                hosterName = "$prefix${player.player_hosting}",
                internalData = HosterData(playerName, prefix).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val serverUrl = hoster.hosterUrl
        val data = hoster.internalData.parseAs<HosterData>()
        val prefix = data.prefix
        return when {
            data.playerName == "mega" -> {
                megaExtractor.videosFromUrl(serverUrl, prefix)
            }

            // Byse is Filemoon's platform; the API labels its players either way
            data.playerName.contains("filemoon") || data.playerName.contains("byse") -> {
                withContext(Dispatchers.IO) { filemoonExtractor.videosFromUrl(serverUrl.toEmbedUrl(), "${prefix}Filemoon - ", headers) }
            }

            serverUrl.contains("vk.com") -> {
                vkExtractor.videosFromUrl(serverUrl, prefix)
            }

            serverUrl.contains("mp4upload") -> {
                mp4uploadExtractor.videosFromUrl(serverUrl, headers, prefix)
            }

            serverUrl.contains("cda.pl") -> {
                cdaExtractor.getVideosFromUrl(serverUrl, headers, prefix)
            }

            serverUrl.contains("dailymotion") -> {
                dailymotionExtractor.videosFromUrl(serverUrl, "${prefix}Dailymotion -")
            }

            serverUrl.contains("sibnet.ru") -> {
                sibnetExtractor.videosFromUrl(serverUrl, prefix)
            }

            serverUrl.contains("dood") -> {
                doodExtractor.videosFromUrl(serverUrl, "${prefix}Dood")
            }

            serverUrl.contains("lycoris.cafe") -> {
                lycorisExtractor.getVideosFromUrl(serverUrl, headers, prefix)
            }

            serverUrl.contains("lulu") -> {
                luluExtractor.videosFromUrl(serverUrl, prefix)
            }

            serverUrl.contains("drive.google.com") -> {
                val regex = Regex("/d/([a-zA-Z0-9_-]+)")
                val id = regex.find(serverUrl)?.groupValues?.get(1).toString()
                googledriveExtractor.videosFromUrl(id, "${prefix}Gdrive -")
            }

            serverUrl.contains("strmup.to") -> {
                streamupExtractor.getVideosFromUrl(serverUrl, headers, prefix)
            }

            else -> emptyList()
        }.sortVideos()
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString("preferred_server", "cda.pl")!!
        return sortedWith(
            compareBy<Hoster> { AI_LABEL_REGEX.containsMatchIn(it.hosterName) }
                .thenByDescending {
                    it.hosterName.contains(server, ignoreCase = true) ||
                        it.hosterUrl.contains(server, ignoreCase = true)
                },
        )
    }

    @Serializable
    private class HosterData(val playerName: String, val prefix: String)

    // ============================= Utilities ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "1080")!!
        val server = preferences.getString("preferred_server", "cda.pl")!!

        return this.sortedWith(
            compareBy<Video> { AI_LABEL_REGEX.containsMatchIn(it.videoTitle) }
                .thenByDescending { it.videoTitle.contains(quality) }
                .thenByDescending { it.videoTitle.contains(server, true) },
        )
    }

    private val dateFormat by lazy { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()) }

    private fun parseStatus(statusString: String): Int = when {
        statusString.lowercase().contains("currently airing") -> SAnime.ONGOING
        statusString.lowercase().contains("finished airing") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferowana jakość"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"
        }
        val videoServerPref = ListPreference(screen.context).apply {
            key = "preferred_server"
            title = "Preferowany serwer"
            entries = arrayOf("cda.pl", "Dailymotion", "Mp4upload", "Sibnet", "vk.com", "Mega")
            entryValues = arrayOf("cda.pl", "Dailymotion", "Mp4upload", "Sibnet", "vk.com", "mega")
            setDefaultValue("cda.pl")
            summary = "%s"
        }

        screen.addPreference(videoQualityPref)
        screen.addPreference(videoServerPref)
    }

    @Serializable
    class StudiosMAL(
        val name: String,
    )

    @Serializable
    data class ApiList(
        val mal_id: Int,
        val adult_content: Boolean,
        val title: String,
        val title_en: String,
        val slug: String,
        val cover: String,
        val genres: List<String>,
        val broadcast_day: String?,
        val aired_from: String?,
        val episodes: Int?,
        val season: String,
        val season_year: Int,
        val series_type: String,
    )

    @Serializable
    data class ApiSearch(
        val mal_id: Int,
        val ani_id: Int?,
        val title: String,
        val title_en: String,
        val slug: String,
        val cover: String,
        val adult_content: Boolean,
        val series_type: String,
        val episodes: Int?,
        val season: String,
        val season_year: Int,
    )

    @Serializable
    data class ApiDetail(
        val id: Int,
        val mal_id: Int,
        val ani_id: Int?,
        val adult_content: Boolean,
        val title: String,
        val title_en: String,
        val slug: String,
        val description: String,
        val cover: String,
        val bg: String?,
        val genres: List<String>,
        val broadcast_day: String?,
        val aired_from: String?,
        val episodes: Int?,
        val season: String,
        val season_year: Int,
        val series_type: String,
        val ads: String?,
        val modified: String?,
    )

    @Serializable
    data class EpisodeList(
        val anime_id: String,
        val anime_episode_number: Float,
        val isInverted: Boolean,
        val created_at: String,
        val bg: String?,
    )

    @Serializable
    data class VideoList(
        val id: Int,
        val anime_id: String,
        val anime_episode_number: Float,
        val player: String,
        val player_hosting: String,
        val created_at: String,
        val translator: Boolean,
        val translator_title: String,
        val translator_url: String?,
        val isInverted: Boolean,
        val bg: String?,
    )

    companion object {
        private val AI_LABEL_REGEX = Regex("""\bAI\b""", RegexOption.IGNORE_CASE)
    }
}
