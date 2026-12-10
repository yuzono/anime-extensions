package eu.kanade.tachiyomi.animeextension.en.animegg

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.head
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class AnimeGG :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val preferredVersion: String
        get() = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!.trim('[', ']')

    private val preferredQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSeriesPage(
        page,
        "$baseUrl/popular-series".toHttpUrl().newBuilder(),
    )

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = "$baseUrl/releases".toHttpUrl().newBuilder()
            .addQueryParameter("limit", RELEASES_PAGE_SIZE.toString())
            .addQueryParameter("start", ((page - 1) * RELEASES_PAGE_SIZE).toString())
            .build()
        val items = client.get(url).useAsJsoup().select("li.fea.release")
        val animes = items.mapNotNull { element ->
            val link = element.selectFirst("a.releaseLink") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text()
                thumbnail_url = element.selectFirst(".releaseImg img")?.absUrl("src")
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, items.size == RELEASES_PAGE_SIZE)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null) {
            if (queryUrl.host.removePrefix("www.") != baseUrl.toHttpUrl().host.removePrefix("www.")) throw Exception("Unsupported url")
            return AnimesPage(listOf(getAnimeFromUrl(queryUrl)), false)
        }

        if (query.isNotBlank()) {
            val url = "$baseUrl/search/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("start", ((page - 1) * SEARCH_PAGE_SIZE).toString())
                .build()
            val items = client.get(url).useAsJsoup().select("a.mse")
            val animes = items.mapNotNull { element ->
                SAnime.create().apply {
                    setUrlWithoutDomain(element.absUrl("href"))
                    title = element.selectFirst(".first h2")?.text() ?: return@mapNotNull null
                    thumbnail_url = element.selectFirst("img")?.absUrl("src")
                }
            }
            return AnimesPage(animes, items.size == SEARCH_PAGE_SIZE)
        }

        val genre = filters.firstInstance<GenreFilter>().toUriPart()
        if (genre.isNotEmpty()) {
            return getSeriesPage(page, baseUrl.toHttpUrl().newBuilder().addPathSegment("genre").addPathSegment(genre))
        }

        val url = "$baseUrl/popular-series".toHttpUrl().newBuilder()
        filters.firstInstance<SortFilter>().addTo(url)
        filters.firstInstance<StatusFilter>().addTo(url)
        return getSeriesPage(page, url)
    }

    private suspend fun getSeriesPage(page: Int, url: HttpUrl.Builder): AnimesPage {
        url.addQueryParameter("start", ((page - 1) * SERIES_PAGE_SIZE).toString())
        val items = client.get(url.build()).useAsJsoup().select("li.fea")
        val animes = items.mapNotNull { element ->
            val link = element.selectFirst(".rightpop > a") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text()
                thumbnail_url = element.selectFirst(".img img")?.absUrl("src")
                genre = element.select(".tags a[href^=/genre/]").joinToString { it.text() }.ifEmpty { null }
                status = parseStatus(element.select(".tags a.disabled").text())
            }
        }
        return AnimesPage(animes, items.size == SERIES_PAGE_SIZE)
    }

    private suspend fun getAnimeFromUrl(url: HttpUrl): SAnime {
        val document = client.get(url).useAsJsoup()
        val seriesDocument = if (url.pathSegments.firstOrNull() == "series") {
            document
        } else {
            val seriesUrl = document.selectFirst(".nap a[href^=/series/]")?.absUrl("href")
                ?: throw Exception("Unsupported url")
            client.get(seriesUrl).useAsJsoup()
        }
        return parseDetails(seriesDocument).apply {
            setUrlWithoutDomain(seriesDocument.location().toHttpUrl().newBuilder().fragment(null).build().toString())
            initialized = true
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document) else episodes,
        )
    }

    private fun parseDetails(document: Document): SAnime = SAnime.create().apply {
        val info = document.select(".media-body .infoami span").associate {
            it.text().substringBefore(":").trim() to it.text().substringAfter(":").trim()
        }
        title = document.selectFirst(".media-body h1")!!.text()
        thumbnail_url = document.selectFirst(".media > a img.media-object")?.absUrl("src")
        genre = document.select(".tagscat a").joinToString { it.text() }.ifEmpty { null }
        status = parseStatus(info["Status"].orEmpty())
        description = buildString {
            document.selectFirst("p.ptext")?.wholeText()?.trim()?.let(::append)
            info["Alternate Titles"]?.takeIf(String::isNotEmpty)?.let {
                if (isNotEmpty()) append("\n\n")
                append("Alternate Titles: ", it)
            }
        }.ifEmpty { null }
    }

    private fun parseEpisodes(document: Document): List<SEpisode> = document.select("ul.newmanga > li > div").map { element ->
        val link = element.selectFirst("a.anm_det_pop")!!
        val number = EPISODE_NUMBER_REGEX.find(link.text())?.groupValues
        val title = element.selectFirst(".anititle")?.text().orEmpty()
        SEpisode.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            number?.get(1)?.toFloatOrNull()?.let { episode_number = it }
            name = when {
                number == null -> title.ifEmpty { link.text() }
                title.isEmpty() || title == "Episode ${number[0]}" -> "Episode ${number[0]}"
                else -> "Episode ${number[0]} - $title"
            }
            scanlator = element.select(".btn-subbed, .btn-dubbed, .btn-raw").joinToString { it.text() }.ifEmpty { null }
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val hosters = document.select("#videos a[data-toggle=tab]").map { tab ->
            val version = tab.attr("data-version").replaceFirstChar(Char::uppercase)
            val embedUrl = baseUrl.toHttpUrl().newBuilder().addPathSegment("embed").addPathSegment(tab.attr("data-id")).build()
            Hoster(hosterUrl = embedUrl.toString(), hosterName = "${tab.attr("data-mirror")} ($version)")
        }
        val preferred = hosters.firstOrNull { isPreferredVersion(it.hosterName) } ?: return hosters
        val videos = fetchVideoList(preferred)
        // The other versions are only needed when the preferred one has no working file
        return hosters.map {
            if (it === preferred) {
                Hoster(hosterUrl = it.hosterUrl, hosterName = it.hosterName, videoList = videos)
            } else {
                Hoster(hosterUrl = it.hosterUrl, hosterName = it.hosterName, lazy = videos.isNotEmpty())
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> = sortedByDescending { isPreferredVersion(it.hosterName) }

    private fun isPreferredVersion(hosterName: String) = hosterName.endsWith("($preferredVersion)", ignoreCase = true)

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val script = client.get(hoster.hosterUrl).useAsJsoup()
            .selectFirst("script:containsData(var videoSources)")?.data()
            ?: return emptyList()
        val headers = headersBuilder().set("Referer", "$baseUrl/").build()
        return VIDEO_SOURCE_REGEX.findAll(script).toList().parallelMapNotNull { match ->
            val (file, label) = match.destructured
            val videoUrl = hoster.hosterUrl.toHttpUrl().resolve(file)!!
            // Unavailable files redirect to /500/video.mp4
            val location = noRedirectClient.head(videoUrl, headers, ensureSuccess = false).use { it.header("Location") }
            if (location?.toHttpUrlOrNull()?.pathSegments?.firstOrNull() == "500") return@parallelMapNotNull null
            Video(
                videoUrl = videoUrl.toString(),
                videoTitle = label,
                resolution = label.removeSuffix("p").toIntOrNull(),
                headers = headers,
            )
        }.sortedWith(
            compareByDescending<Video> { it.resolution == preferredQuality.toInt() }
                .thenByDescending { it.resolution },
        ).mapIndexed { index, video ->
            video.copy(preferred = index == 0 && isPreferredVersion(hoster.hosterName))
        }
    }

    private fun parseStatus(text: String) = when {
        "Ongoing" in text -> SAnime.ONGOING
        "Completed" in text -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            title = "Preferred version",
            entries = listOf("Subbed", "Dubbed", "Raw"),
            entryValues = listOf("[SUBBED]", "[DUBBED]", "[RAW]"),
            default = PREF_LANGUAGE_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = PREF_QUALITY_VALUES.map { "${it}p" },
            entryValues = PREF_QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val SERIES_PAGE_SIZE = 25
        private const val RELEASES_PAGE_SIZE = 25
        private const val SEARCH_PAGE_SIZE = 100

        private val EPISODE_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)(?:-\d+(?:\.\d+)?)?$""")
        private val VIDEO_SOURCE_REGEX = Regex("""file:\s*"([^"]+)",\s*label:\s*"([^"]+)"""")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[SUBBED]"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480", "360")
    }
}
