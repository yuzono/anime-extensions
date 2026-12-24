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
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.FormBody
import org.jsoup.nodes.Document

@Source
abstract class ArabAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/api?page=$page")
        .parseAs<PopularAnimeResponse>()
        .toAnimesPage()

    private fun PopularAnimeResponse.toAnimesPage(): AnimesPage {
        val animeList = Shows.mapNotNull {
            runCatching {
                val animeJson = it.decodeBase64().parseAs<AnimeItem>()
                SAnime.create().apply {
                    setUrlWithoutDomain(animeJson.info_src)
                    title = animeJson.anime_name
                    thumbnail_url = animeJson.anime_cover_image_url
                }
            }.getOrNull()
        }
        return AnimesPage(animeList, current_page < last_page)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val latestEpisodes = client.get(baseUrl).useAsJsoup().select("div.as-episode")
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
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isEmpty()) {
            val type = filters.asQueryPart<TypeFilter>()
            val status = filters.asQueryPart<StatusFilter>()
            val order = filters.asQueryPart<OrderFilter>()
            return client.get("$baseUrl/api?order=$order&type=$type&stat=$status&tags=&page=$page")
                .parseAs<PopularAnimeResponse>()
                .toAnimesPage()
        }

        val body = FormBody.Builder().add("searchq", query).build()
        val searchResult = client.post("$baseUrl/searchq", body).useAsJsoup().select("div.show")
        val animeList = searchResult.map {
            SAnime.create().apply {
                setUrlWithoutDomain(it.selectFirst("a")!!.attr("href"))
                title = it.selectFirst("h3")!!.text()
                thumbnail_url = it.selectFirst("img")?.absUrl("src")
            }
        }
        return AnimesPage(animeList, false)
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
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}").useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseAnimeDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodeList(document) else episodes,
        )
    }

    private fun parseAnimeDetails(document: Document, anime: SAnime): SAnime {
        val showData = document.selectFirst("div#data")!!
            .text()
            .decodeBase64()

        val details = showData.parseAs<ShowItem>().show[0]
        return SAnime.create().apply {
            url = anime.url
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
    private fun parseEpisodeList(document: Document): List<SEpisode> {
        val showData = document.selectFirst("div#data")
            ?.text()
            ?.decodeBase64()
            ?: return emptyList()

        return showData.parseAs<ShowItem>().EPS.map {
            SEpisode.create().apply {
                name = it.episode_name
                episode_number = it.episode_number.toFloat()
                setUrlWithoutDomain(it.`info-src`)
            }
        }.reversed()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val watchData = client.get("$baseUrl${episode.url}").useAsJsoup()
            .selectFirst("div#datawatch")
            ?.text()
            ?.decodeBase64()
            ?: return emptyList()

        val selectServer = watchData.parseAs<Episode>().ep_info.firstOrNull()
            ?.stream_servers?.firstOrNull()
            ?.decodeBase64()
            ?: return emptyList()

        return client.get(selectServer).useAsJsoup()
            .select("option")
            .mapNotNull { option ->
                val url = runCatching { option.attr("data-src").decodeBase64() }.getOrNull()
                    ?.takeIf { it.contains("$baseUrl/embed") }
                    ?: return@mapNotNull null
                Hoster(hosterUrl = url, hosterName = option.text())
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = client.get(hoster.hosterUrl)
        .useAsJsoup()
        .select("source")
        .mapNotNull { source ->
            val videoUrl = source.absUrl("src")
            if (videoUrl.isNotEmpty() && !videoUrl.contains("static")) {
                val quality = source.attr("label").let { q ->
                    if (q.contains("p")) q else q + "p"
                }
                Video(videoUrl = videoUrl, videoTitle = "${hoster.hosterName}: $quality")
            } else {
                null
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
