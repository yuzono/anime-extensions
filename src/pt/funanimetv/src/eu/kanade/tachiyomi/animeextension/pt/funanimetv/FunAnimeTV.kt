package eu.kanade.tachiyomi.animeextension.pt.funanimetv

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.pt.funanimetv.dto.GetAppDetailsResponse
import eu.kanade.tachiyomi.animeextension.pt.funanimetv.dto.GetHomeVideosResponse
import eu.kanade.tachiyomi.animeextension.pt.funanimetv.dto.SearchVideoItemDto
import eu.kanade.tachiyomi.animeextension.pt.funanimetv.dto.SingleVideoItemDto
import eu.kanade.tachiyomi.animeextension.pt.funanimetv.dto.VideoByCatItemDto
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toHex
import keiyoushi.utils.toJsonString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.security.MessageDigest

@Source
abstract class FunAnimeTV :
    AniSource(),
    ConfigurableAnimeSource {

    val apiUrl by lazy {
        "$baseUrl/api.php"
    }

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder().apply {
        set("User-Agent", "Dalvik/2.1.0 (Linux; U; Android 16; M2007J20CG Build/BP3A.250905.014)")
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .rateLimit(5)
        .retryOnConnectionFailure(true)

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request {
        val body = createRequestJson("get_home_videos")

        return POST(apiUrl, headers, body)
    }

    private fun popularParse(response: Response): AnimesPage {
        val json = response.getByArrayKey<GetHomeVideosResponse>()

        val animes = json.mostViewed.map {
            SAnime.create().apply {
                url = baseUrl.toHttpUrl().newBuilder().apply {
                    addQueryParameter("cid", it.cid)
                    if (it.isTemporada) {
                        addQueryParameter("tid", it.tid)
                    }
                }.build().toString()
                title = it.categoryName
                description = it.sinopse
                genre = it.genero
                thumbnail_url = it.categoryImage
            }
        }

        return AnimesPage(animes, false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val body = createRequestJson("get_home_videos")

        return POST(apiUrl, headers, body)
    }

    private fun latestParse(response: Response): AnimesPage {
        val json = response.getByArrayKey<GetHomeVideosResponse>()

        val animes = json.latestVideo.map { vid ->
            val category = json.allVideoCat.find { cat -> cat.categoryName == vid.categoryName }
            val urlBuilder = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("id", vid.id)
            }

            SAnime.create().apply {
                title = "${vid.categoryName} | Legendado"
                description = vid.videoTitle
                thumbnail_url = vid.videoThumbnailB
                category?.let {
                    description = category.sinopse
                    thumbnail_url = category.categoryImage
                    urlBuilder.addQueryParameter("cid", category.cid)
                    urlBuilder.addQueryParameter("tid", category.tid)
                }
                url = urlBuilder.build().toString()
            }
        } + json.latestVideoDub.map { vid ->
            val category = json.allVideoCat.find { cat -> cat.categoryName == vid.categoryName }
            val urlBuilder = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("id", vid.id)
            }

            SAnime.create().apply {
                title = "${vid.categoryName} | Dublado"
                description = vid.videoTitle
                thumbnail_url = vid.videoThumbnailB
                category?.let {
                    description = category.sinopse
                    thumbnail_url = category.categoryImage
                    urlBuilder.addQueryParameter("cid", category.cid)
                    urlBuilder.addQueryParameter("tid", category.tid)
                }
                url = urlBuilder.build().toString()
            }
        }

        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = FunAnimeTVFilters.getSearchParameters(filters)

        val data = buildJsonObject {
            put("search_text", query)
            put("title_type", null)
            put("content_type", null)
            put("category", null)

            if (params.genre.isNotBlank()) {
                put("category", params.genre)
            }
        }

        val body = createRequestJson("get_search_video", data)

        return POST(apiUrl, headers, body)
    }

    private fun searchParse(response: Response): AnimesPage {
        val json = response.getByArrayKey<List<SearchVideoItemDto>>()

        val animes = json.map {
            SAnime.create().apply {
                url = baseUrl.toHttpUrl().newBuilder().apply {
                    addQueryParameter("cid", it.cid)
                    if (it.isTemporada) {
                        addQueryParameter("tid", it.tid)
                    }
                }.build().toString()
                title = if (it.isTemporada) {
                    "${it.categoryName} | ${it.tempName}"
                } else {
                    "${it.categoryName} | ${it.audioType}"
                }
                description = it.sinopse
                genre = it.genero
                thumbnail_url = it.categoryImage
            }
        }

        return AnimesPage(animes, false)
    }

    override fun getFilterList() = FunAnimeTVFilters.FILTER_LIST

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) detailsUpdate(anime) else anime
        val updatedEpisodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(updatedAnime)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun detailsUpdate(anime: SAnime): SAnime {
        val url = anime.url.toHttpUrl()

        val cid = url.queryParameter("cid")
        val tid = url.queryParameter("tid")
        val id = url.queryParameter("id")

        if (cid.isNullOrBlank() && !id.isNullOrBlank()) {
            val params = buildJsonObject {
                put("video_id", id)
            }
            val form = createRequestJson("get_single_video", params)

            val request = POST(apiUrl, headers, form)

            val data = client.newCall(request)
                .execute()
                .getByArrayKey<List<SingleVideoItemDto>>()
                .first()

            anime.url = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("cid", data.catId)
                addQueryParameter("tid", data.tempId)
            }.build().toString()
            anime.title = "${data.categoryName} | ${data.tempName}"
            anime.thumbnail_url = data.tempImage
        }

        return anime
    }

    // ============================== Episodes ==============================
    private suspend fun episodeRequest(anime: SAnime): Request {
        val url = detailsUpdate(anime).url.toHttpUrl()

        val cid = url.queryParameter("cid")
        val tid = url.queryParameter("tid")

        val params = buildJsonObject {
            put("cat_id", cid)
            put("page", 1)

            if (!tid.isNullOrBlank()) {
                put("tid", tid)
            }
        }
        val form = createRequestJson("get_video_by_cat_id", params)

        return POST(apiUrl, headers, form)
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val json = response.getByArrayKey<List<VideoByCatItemDto>>()

        return json.map {
            SEpisode.create().apply {
                url = baseUrl.toHttpUrl().newBuilder().apply {
                    addQueryParameter("id", it.id)
                }.build().toString()
                name = it.videoTitle
                episode_number = it.videoEp.split(" ")[1].toFloatOrNull() ?: 1F
                scanlator = it.videoEp
            }
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videoRequest(episode: SEpisode): Request {
        val url = episode.url.toHttpUrl()

        val id = url.queryParameter("id")

        val params = buildJsonObject {
            put("video_id", id)
        }
        val form = createRequestJson("get_single_video", params)

        return POST(apiUrl, headers, form)
    }

    private fun videosParse(response: Response): List<Video> {
        val json = response.getByArrayKey<List<SingleVideoItemDto>>().first()

        val videos = mutableListOf<Video>()

        if (json.videoUrlSd.startsWith("http")) {
            val videoUrl = json.videoUrl
            videos.add(Video(videoUrl = videoUrl, videoTitle = "360p"))
        }
        if (json.videoUrl.startsWith("http")) {
            val videoUrl = json.videoUrl
            videos.add(Video(videoUrl = videoUrl, videoTitle = "720p"))
        }
        if (json.videoUrlFhd.startsWith("http")) {
            val videoUrl = json.videoUrl
            videos.add(Video(videoUrl = videoUrl, videoTitle = "1080p"))
        }

        return videos
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = PREF_LANGUAGE_TITLE
            entries = PREF_LANGUAGE_VALUES
            entryValues = PREF_LANGUAGE_VALUES
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(lang) }
                .thenByDescending { it.videoTitle.contains(quality) }
                .thenByDescending {
                    REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                },
        )
    }

    fun generateSalt(): String = (1..900).random().toString()

    /**
     * Calcula MD5 hash de uma string
     */
    fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(input.toByteArray(Charsets.UTF_8))
        return digest.toHex()
    }

    private fun createRequestJson(
        methodName: String,
        additionalParams: JsonObject? = null,
        singSalt: String? = null,
    ): RequestBody {
        val jsonObject = buildJsonObject {
            val salt = generateSalt()
            val sign = singSalt ?: constants.signSalt
            put("salt", salt)
            put(
                "sign",
                md5("$sign$salt"),
            )
            put("method_name", methodName)

            // Adiciona parâmetros adicionais se fornecidos
            additionalParams?.forEach { (key, value) ->
                put(key, value)
            }
        }

        val jsonString = jsonObject.toJsonString()

        val base64Data = Base64.encodeToString(
            jsonString.toByteArray(Charsets.UTF_8),
            Base64.NO_PADDING,
        )

        return FormBody.Builder()
            .add("data", base64Data)
            .build()
    }

    private inline fun <reified T> Response.getByArrayKey(key: String? = null): T {
        val json = this.parseAs<Map<String, T>>()
        return json[key ?: constants.arrayPadrao]
            ?: throw IllegalStateException("Chave '${constants.arrayPadrao}' não encontrada na resposta")
    }

    private val constants: Constants by lazy {
        val form = createRequestJson(
            "get_app_details",
            null,
            "JbWIGaSQOVoJLYCF0RU",
        )

        val request = POST("$baseUrl/valid_g.php", headers, form)

        val appDetails = client.newCall(request)
            .execute()
            .getByArrayKey<List<GetAppDetailsResponse>>(NAME_INIT)
            .first()

        Constants(
            signSalt = appDetails.singsalt,
            arrayPadrao = appDetails.arrayPadrao,
        )
    }

    class Constants(
        val signSalt: String,
        val arrayPadrao: String,
    )

    companion object {
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
        private val NAME_INIT = "FUN_ANIME_01"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Qualidade preferida"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("480p", "720p", "1080p")

        private const val PREF_LANGUAGE_KEY = "pref_language"
        private const val PREF_LANGUAGE_DEFAULT = "Legendado"
        private const val PREF_LANGUAGE_TITLE = "Língua/tipo preferido"
        private val PREF_LANGUAGE_VALUES = arrayOf("Legendado", "Dublado")
    }
}
