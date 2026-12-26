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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val sdf = SimpleDateFormat("yyyy-MM", Locale.ROOT)
        val currentDate = sdf.format(Date())
        return animesPage("$baseUrl/best/$currentDate/${page - 1}".toHttpUrl())
    }

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).asJsoup()
        val animes = document.select(POPULAR_SELECTOR).mapNotNull(::animeFromElement)
        val hasNextPage = document.selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst("div.thumb > a")
            ?.takeIf { it.attr("href").isNotBlank() }
            ?.absUrl("href")?.ifEmpty { null } ?: return null
        val title = element.selectFirst("div.thumb-under > p > a, div.thumb-under > a.title")?.text()?.ifEmpty { null } ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(link)
            this.title = title
            thumbnail_url = element.selectFirst("div.thumb img")?.attr("abs:data-src")
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val tag = filters.firstInstanceOrNull<Tags>()?.state.orEmpty()
        val text = query.ifBlank { tag }
        if (text.isBlank()) return getPopularAnime(page)
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("search/hits")
            .addPathSegment(text)
            .addPathSegment((page - 1).toString())
            .build()
        return animesPage(url)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) animeDetailsParse(client.get(baseUrl + anime.url).asJsoup(), anime.url) else anime,
        episodes = if (fetchEpisodes) listOf(episodeFromAnime(anime)) else episodes,
    )

    private fun animeDetailsParse(document: Document, url: String): SAnime {
        val anime = SAnime.create()
        anime.url = url
        anime.title = document.select("#video-content-metadata > div.clear-infobar strong").text()
        anime.author = document.select("#video-content-metadata > div.clear-infobar span a").text()
        anime.description = document.select("#video-content-metadata > p").text().replace("\n", "")
        anime.genre = document.select("#video-content-metadata > div.metadata-row.video-tags > a:not(.suggestion)").joinToString { it.text() }
        anime.status = SAnime.COMPLETED
        return anime
    }

    private fun episodeFromAnime(anime: SAnime) = SEpisode.create().apply {
        name = "Video"
        url = anime.url
        date_upload = System.currentTimeMillis()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).asJsoup()
        val script = document.selectFirst("script:containsData(html5player.setVideoUrl)")?.data()
            ?: return emptyList()
        val videos = VIDEO_SETTERS.mapNotNull { (title, setter) ->
            val videoUrl = script.substringAfter("html5player.$setter('", "").substringBefore("')")
            if (videoUrl.isEmpty()) return@mapNotNull null
            Video(videoUrl = videoUrl, videoTitle = title, headers = headers)
        }
        return if (videos.isEmpty()) emptyList() else videos.toHosterList()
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

    companion object {
        private const val POPULAR_SELECTOR = "div.thumb-block[id^=video]"
        private const val NEXT_PAGE_SELECTOR = "div.pagination a.next"

        private val VIDEO_SETTERS = listOf(
            "Low" to "setVideoUrlLow",
            "HLS" to "setVideoHLS",
            "High" to "setVideoUrlHigh",
        )
    }
}
