package eu.kanade.tachiyomi.animeextension.all.xvideos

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
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Element

@Source
abstract class Xvideos :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // With the site's session cookie, search results link to /search-video/<token>/<hash> instead of the video page
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder {
        val appCookieJar = network.client.cookieJar
        return cookieJar(
            object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = appCookieJar.saveFromResponse(url, cookies.filterNot { it.name == SESSION_COOKIE })

                override fun loadForRequest(url: HttpUrl) = appCookieJar.loadForRequest(url).filterNot { it.name == SESSION_COOKIE }
            },
        )
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage(newVideosUrl(page))

    // The site's pages count from 0, and the first one has no number in the path
    private fun newVideosUrl(page: Int): HttpUrl = (if (page == 1) "$baseUrl/" else "$baseUrl/new/${page - 1}").toHttpUrl()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val tagFilter = filters.firstInstanceOrNull<Tags>()
        val url = when {
            query.isNotBlank() -> baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("k", query)
                .addQueryParameter("p", (page - 1).toString())
                .build()
            tagFilter != null && tagFilter.state.isNotBlank() -> baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("tags")
                .addPathSegment(tagFilter.state)
                .apply { if (page > 1) addPathSegment((page - 1).toString()) }
                .build()
            else -> newVideosUrl(page)
        }
        return fetchAnimesPage(url)
    }

    private suspend fun fetchAnimesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(ANIME_SELECTOR).mapNotNull(::animeFromElement)
        return AnimesPage(animes, document.selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    // Search results also hold pornstar and channel profiles, which have no title link
    private fun animeFromElement(element: Element): SAnime? {
        val titleLink = element.selectFirst("div.thumb-under p.title a") ?: return null
        return SAnime.create().apply {
            // Listings may add segments (a listing id, the THUMBNUM placeholder) between the video id and its slug.
            // Other links, such as /search-video/<token>/<hash>, are kept whole: the site redirects them to the video.
            val segments = element.selectFirst("div.thumb-inside div.thumb a")!!.absUrl("href")
                .toHttpUrl().encodedPathSegments.filter(String::isNotEmpty)
            url = (if (segments.size > 2 && segments.first().startsWith("video.")) listOf(segments.first(), segments.last()) else segments)
                .joinToString("/", prefix = "/")
            title = titleLink.ownText()
            thumbnail_url = element.select("div.thumb-inside div.thumb a img").attr("data-src")
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchAnimeDetails(anime) else anime,
        episodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    name = "Video"
                    url = anime.url
                    date_upload = System.currentTimeMillis()
                },
            )
        } else {
            episodes
        },
    )

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime {
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnime.create().apply {
            url = anime.url
            thumbnail_url = anime.thumbnail_url
            title = document.selectFirst("h2.page-title")!!.ownText()
            description = ""
            author = document.selectFirst("div.video-metadata li.main-uploader span.name")?.text()
            artist = document.select("div.video-metadata li.model span.name").joinToString { it.text() }
            genre = document.select("div.video-metadata a.is-keyword").joinToString { it.text() }
            status = SAnime.COMPLETED
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val script = document.selectFirst("script:containsData(html5player.setVideoUrl)")?.data()
            ?: return emptyList()
        return listOf(
            "Low" to "setVideoUrlLow",
            "HLS" to "setVideoHLS",
            "High" to "setVideoUrlHigh",
        ).mapNotNull { (quality, setter) ->
            val videoUrl = script.substringAfter("html5player.$setter('", "").substringBefore("')")
            if (videoUrl.isEmpty()) return@mapNotNull null
            Video(videoUrl = videoUrl, videoTitle = quality, headers = headers)
        }.toHosterList()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "HLS")
        return sortedByDescending { it.videoTitle == quality }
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
        }
        screen.addPreference(videoQualityPref)
    }

    companion object {
        private const val SESSION_COOKIE = "session_token"
        private const val ANIME_SELECTOR = "div#main div#content div.mozaique.cust-nb-cols > div.thumb-block"
        private const val NEXT_PAGE_SELECTOR = "a.no-page.next-page"
    }
}
