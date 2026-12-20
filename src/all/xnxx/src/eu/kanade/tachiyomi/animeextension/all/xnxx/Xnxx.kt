package eu.kanade.tachiyomi.animeextension.all.xnxx

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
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
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Source
abstract class Xnxx :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun popularRequest(page: Int): Request {
        val sdf = SimpleDateFormat("yyyy-MM", Locale.getDefault())
        val currentDate = sdf.format(Date())
        return GET("$baseUrl/best/$currentDate/${page - 1}")
    }

    private fun popularAnimeSelector(): String = "div[id*='video_'].thumb-block"

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain("$baseUrl${element.select("div.thumb-inside div.thumb > a").attr("href")}")
        anime.title = element.select("div.thumb-under > p > a").text()
        anime.thumbnail_url = element.select("div.thumb-inside div.thumb img[id*='pic_']").attr("data-src")
        return anime
    }

    private fun popularAnimeNextPageSelector(): String = "#content-thumbs div.pagination ul li a.next"

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select(popularAnimeSelector()).map(::popularAnimeFromElement),
        selectFirst(popularAnimeNextPageSelector()) != null,
    )

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { it.asJsoup().toAnimesPage() }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val tagFilter = filters.find { it is Tags } as Tags
        val calcPage = page - 1
        return when {
            query.isNotBlank() -> GET("$baseUrl/search/hits/$query/$calcPage", headers)
            tagFilter.state.isNotBlank() -> GET("$baseUrl/search/hits/${tagFilter.state}/$calcPage")
            else -> popularRequest(page)
        }
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) detailsParse(anime) else anime,
        episodes = if (fetchEpisodes) episodeList(anime) else episodes,
    )

    private suspend fun detailsParse(anime: SAnime): SAnime {
        val document = client.newCall(GET(getAnimeUrl(anime))).awaitSuccess().use { it.asJsoup() }
        return SAnime.create().apply {
            title = document.select("#video-content-metadata > div.clear-infobar strong").text()
            author = document.select("#video-content-metadata > div.clear-infobar span a").text()
            description = document.select("#video-content-metadata > p").text().replace("\n", "")
            genre = document.select("#video-content-metadata > div.metadata-row.video-tags > a").joinToString { it.text() }
            status = SAnime.COMPLETED
            url = anime.url
        }
    }

    private fun episodeList(anime: SAnime): List<SEpisode> = listOf(
        SEpisode.create().apply {
            name = "Video"
            setUrlWithoutDomain(getAnimeUrl(anime))
            date_upload = System.currentTimeMillis()
        },
    )

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(getEpisodeUrl(episode))).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val sourcesJson = document.select("script:containsData(html5player.setVideoUrl)").toString()
        val lowQuality = sourcesJson.substringAfter("VideoUrlLow('").substringBefore("')")
        val hlsQuality = sourcesJson.substringAfter("setVideoHLS('").substringBefore("')")
        val highQuality = sourcesJson.substringAfter("VideoUrlHigh('").substringBefore("')")
        return listOf(
            Video(videoUrl = lowQuality, videoTitle = "Low"),
            Video(videoUrl = hlsQuality, videoTitle = "HLS"),
            Video(videoUrl = highQuality, videoTitle = "High"),
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "HLS")
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle == quality) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Search by text does not affect the filter"),
        Tags("Tag"),
    )

    internal class Tags(name: String) : AnimeFilter.Text(name)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("High", "Low", "HLS")
            entryValues = arrayOf("High", "Low", "HLS")
            setDefaultValue("HLS")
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
}
