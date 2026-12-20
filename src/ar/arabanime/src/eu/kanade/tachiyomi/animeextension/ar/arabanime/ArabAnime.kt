package eu.kanade.tachiyomi.animeextension.ar.arabanime

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.ar.arabanime.dto.AnimeItem
import eu.kanade.tachiyomi.animeextension.ar.arabanime.dto.Episode
import eu.kanade.tachiyomi.animeextension.ar.arabanime.dto.PopularAnimeResponse
import eu.kanade.tachiyomi.animeextension.ar.arabanime.dto.ShowItem
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy

@Source
abstract class ArabAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request = GET("$baseUrl/api?page=$page")

    private fun popularParse(response: Response): AnimesPage {
        val responseJson = json.decodeFromString<PopularAnimeResponse>(response.body.string())
        val animeList = responseJson.Shows.mapNotNull {
            runCatching {
                val animeJson = json.decodeFromString<AnimeItem>(it.decodeBase64())
                SAnime.create().apply {
                    setUrlWithoutDomain(animeJson.info_src)
                    title = animeJson.anime_name
                    thumbnail_url = animeJson.anime_cover_image_url
                }
            }.getOrNull()
        }
        val hasNextPage = responseJson.current_page < responseJson.last_page
        return AnimesPage(animeList, hasNextPage)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET(baseUrl)

    private fun latestParse(response: Response): AnimesPage {
        val latestEpisodes = response.asJsoup().select("div.as-episode")
        val animeList = latestEpisodes.map {
            SAnime.create().apply {
                val ahref = it.selectFirst("a.as-info")!!
                title = ahref.text()
                val url = ahref.attr("href").replace("watch", "show").substringBeforeLast("/")
                setUrlWithoutDomain(url)

                thumbnail_url = it.selectFirst("img")?.absUrl("src")
            }
        }
        return AnimesPage(animeList, false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request = if (query.isNotEmpty()) {
        val body = FormBody.Builder().add("searchq", query).build()
        POST("$baseUrl/searchq", body = body)
    } else {
        val type = filters.asQueryPart<TypeFilter>()
        val status = filters.asQueryPart<StatusFilter>()
        val order = filters.asQueryPart<OrderFilter>()
        GET("$baseUrl/api?order=$order&type=$type&stat=$status&tags=&page=$page")
    }

    private fun searchParse(response: Response): AnimesPage {
        return if (response.body.contentType() == "application/json".toMediaType()) {
            popularParse(response)
        } else {
            val searchResult = response.asJsoup().select("div.show")
            val animeList = searchResult.map {
                SAnime.create().apply {
                    setUrlWithoutDomain(it.selectFirst("a")!!.attr("href"))
                    title = it.selectFirst("h3")!!.text()
                    thumbnail_url = it.selectFirst("img")?.absUrl("src")
                }
            }
            return AnimesPage(animeList, false)
        }
    }

    // ============================== filters ==============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("فلترة الموقع"),
        OrderFilter(),
        TypeFilter(),
        StatusFilter(),
    )

    open class QueryPartFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(
        displayName,
        vals.map { it.first }.toTypedArray(),
    ) {
        fun toQueryPart() = vals[state].second
    }

    private inline fun <reified R> AnimeFilterList.asQueryPart(): String = (firstOrNull { it is R } as? QueryPartFilter)?.toQueryPart() ?: ""

    private class OrderFilter : QueryPartFilter("ترتيب", ORDER_LIST)
    private class TypeFilter : QueryPartFilter("النوع", TYPE_LIST)
    private class StatusFilter : QueryPartFilter("الحالة", STATUS_LIST)

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesFromDocument(document) else episodes,
            )
        }
    }

    private fun detailsParse(document: Document): SAnime {
        val showData = document.selectFirst("div#data")!!
            .text()
            .decodeBase64()

        val details = json.decodeFromString<ShowItem>(showData).show[0]
        return SAnime.create().apply {
            url = "/show-${details.anime_id}/${details.anime_slug}"
            title = details.anime_name
            status = when (details.anime_status) {
                "Ongoing" -> SAnime.ONGOING
                "Completed" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            genre = details.anime_genres
            description = details.anime_description
            thumbnail_url = details.anime_cover_image_url
        }
    }

    // ============================== Episodes ==============================
    private fun episodesFromDocument(document: Document): List<SEpisode> {
        val showData = document.selectFirst("div#data")
            ?.text()
            ?.decodeBase64()
            ?: return emptyList()

        val episodesJson = json.decodeFromString<ShowItem>(showData)
        return episodesJson.EPS.map {
            SEpisode.create().apply {
                name = it.episode_name
                episode_number = it.episode_number.toFloat()
                setUrlWithoutDomain(it.`info-src`)
            }
        }.reversed()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val watchData = response.asJsoup().selectFirst("div#datawatch")
            ?.text()
            ?.decodeBase64()
            ?: return emptyList()

        val serversJson = json.decodeFromString<Episode>(watchData)
        val selectServer = serversJson.ep_info[0].stream_servers[0].decodeBase64()

        val watchPage = client.newCall(GET(selectServer)).execute().asJsoup()
        return watchPage.select("option")
            .map { it.text() to it.attr("data-src").decodeBase64() } // server : url
            .filter { it.second.contains("$baseUrl/embed") } // filter urls
            .flatMap { (name, url) ->
                client.newCall(GET(url)).execute()
                    .asJsoup()
                    .select("source")
                    .mapNotNull { source ->
                        val videoUrl = source.attr("src")
                        if (!videoUrl.contains("static")) {
                            val quality = source.attr("label").let { q ->
                                if (q.contains("p")) q else q + "p"
                            }
                            Video(videoUrl = videoUrl, videoTitle = "$name: $quality")
                        } else {
                            null
                        }
                    }
            }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    // =============================== Preferences ===============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(videoQualityPref)
    }

    private fun String.decodeBase64() = String(Base64.decode(this, Base64.DEFAULT))

    companion object {
        private val ORDER_LIST = arrayOf(
            Pair("اختر", ""),
            Pair("التقييم", "2"),
            Pair("اخر الانميات المضافة", "1"),
            Pair("الابجدية", "0"),
        )

        private val TYPE_LIST = arrayOf(
            Pair("اختر", ""),
            Pair("الكل", ""),
            Pair("فيلم", "0"),
            Pair("انمى", "1"),
        )

        private val STATUS_LIST = arrayOf(
            Pair("اختر", ""),
            Pair("الكل", ""),
            Pair("مستمر", "1"),
            Pair("مكتمل", "0"),
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "240p")
        private val PREF_QUALITY_VALUES by lazy {
            PREF_QUALITY_ENTRIES.map { it.substringBefore("p") }.toTypedArray()
        }
    }
}
