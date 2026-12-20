package eu.kanade.tachiyomi.animeextension.en.pornhub

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.select.Elements
import java.net.InetAddress
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Pornhub :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds)
        .addCookie(
            listOf(
                "accessAgeDisclaimerPH" to "1",
                "hasVisited" to "1",
                "age_verified" to "1",
                "platform" to "pc",
            ),
        )

    // Built per request so the Referer follows the selected mirror.
    private val docHeaders: Headers
        get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    private val preferences by getPreferencesLazy()
    private val playlistUtils by lazy { PlaylistUtils(client) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getVideoListPage("$baseUrl/video?o=ht&page=$page".toHttpUrl())

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getVideoListPage("$baseUrl/video?o=mr&page=$page".toHttpUrl())

    private suspend fun getVideoListPage(url: HttpUrl): AnimesPage {
        val document = client.get(url, docHeaders).use { it.asJsoup() }
        val elements = document.select("li.pcVideoListItem, li.videoBox, ul#videoSearchResult li")
        return AnimesPage(parseVideoCards(elements), hasNextPage(document))
    }

    // ============================== Search ================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.trim().toHttpUrlOrNull()
        if (queryUrl != null) {
            val siteHost = baseUrl.toHttpUrl().host.substringAfter("www.").substringBeforeLast(".")
            if (queryUrl.host.substringAfter("www.").substringBeforeLast(".") != siteHost) throw Exception("Unsupported url")
            val viewKey = queryUrl.queryParameter("viewkey")
                ?.takeIf { queryUrl.encodedPath == "/view_video.php" }
                ?: throw Exception("Unsupported url")
            val path = "/view_video.php?viewkey=$viewKey"
            val anime = fetchAnimeUpdate(SAnime.create().apply { url = path }, emptyList(), fetchDetails = true, fetchEpisodes = false).anime
            return AnimesPage(listOf(anime), false)
        }

        var sort = ""
        var orientation = ""
        var quality = ""
        var duration = ""
        var production = ""
        var category = ""

        for (filter in filters) {
            when (filter) {
                is PornhubFilters.SortFilter -> sort = filter.selectedValue
                is PornhubFilters.OrientationFilter -> orientation = filter.selectedValue
                is PornhubFilters.QualityFilter -> quality = filter.selectedValue
                is PornhubFilters.DurationFilter -> duration = filter.selectedValue
                is PornhubFilters.ProductionFilter -> production = filter.selectedValue
                is PornhubFilters.CategoryFilter -> category = filter.selectedValue
                else -> Unit
            }
        }

        val trimmed = query.trim()
        val url = if (trimmed.isNotEmpty()) {
            val basePath = when (orientation) {
                "gay" -> "$baseUrl/gay/video/search"
                "transgender" -> "$baseUrl/transgender/search"
                else -> "$baseUrl/video/search"
            }
            basePath.toHttpUrl().newBuilder().apply {
                addQueryParameter("search", trimmed)
                addQueryParameter("page", page.toString())
                if (sort.isNotBlank()) addQueryParameter("o", sort)
                if (quality.isNotBlank()) addQueryParameter("hd", "1")
                if (production.isNotBlank()) addQueryParameter("p", production)
                if (category.isNotBlank()) addQueryParameter("c", category)
                if (duration.isNotBlank()) addQueryParameter("m", duration)
            }.build()
        } else {
            val basePath = when (orientation) {
                "gay" -> "$baseUrl/gay/video"
                "transgender" -> "$baseUrl/transgender"
                else -> "$baseUrl/video"
            }
            basePath.toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                if (category.isNotBlank()) addQueryParameter("c", category)
                if (sort.isNotBlank()) addQueryParameter("o", sort)
                if (quality.isNotBlank()) addQueryParameter("hd", "1")
                if (production.isNotBlank()) addQueryParameter("p", production)
                if (duration.isNotBlank()) addQueryParameter("m", duration)
            }.build()
        }

        val document = try {
            client.get(url, docHeaders).use { it.asJsoup() }
        } catch (e: HttpException) {
            // Past the last page of results
            if (e.code == 404) return AnimesPage(emptyList(), false)
            throw e
        }
        if (document.selectFirst(".noResults, h1.searchPageTitle:matches((?i)no results)") != null) {
            return AnimesPage(emptyList(), false)
        }
        val elements = document.select("ul#videoSearchResult li, li.pcVideoListItem, li.videoBox")
        return AnimesPage(parseVideoCards(elements), hasNextPage(document))
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.get(baseUrl + anime.url, docHeaders, CacheControl.FORCE_NETWORK)
                .use { animeDetailsParse(it.asJsoup()) }
                .apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Play Video"
                    episode_number = 1f
                },
            )
        } else {
            episodes
        },
    )

    private fun animeDetailsParse(document: Document): SAnime {
        val uploader = document.selectFirst("div.userInfo a.usernameWrap, a.bolded[href*=/users/], a.bolded[href*=/model/]")?.text()
        val views = document.selectFirst("div.ratingInfo div.views span.count, span.views .count")?.text()
        val rating = document.selectFirst("span.percent")?.text()

        val title = document.selectFirst("h1.title span.inlineFree, h1.title, .video-wrapper h1")?.text()
            ?: document.selectFirst("meta[property=og:title]")!!.attr("content")

        val genres = document.select("div.categoriesWrapper a[href*=/video?c=], div.tagsWrapper a.item")
            .map { it.text() }
            .filter { it.isNotEmpty() }
            .distinct()

        return SAnime.create().apply {
            this.title = title
            author = uploader
            artist = uploader
            genre = genres.joinToString()
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            description = buildString {
                if (!uploader.isNullOrBlank()) append("Uploader: ").append(uploader).append("\n")
                if (!views.isNullOrBlank()) append("Views: ").append(views).append("\n")
                if (!rating.isNullOrBlank()) append("Rating: ").append(rating).append("\n")
            }
            thumbnail_url = document.selectFirst("meta[property=og:image], meta[name=twitter:image]")?.attr("content")
        }
    }

    // ============================= Video Links ============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return extractVideos(document).toHosterList()
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    private suspend fun extractVideos(document: Document): List<Video> {
        val flashvars = document.select("script").firstNotNullOfOrNull { script ->
            FLASHVARS_REGEX.find(script.data())?.groupValues?.getOrNull(1)
        }?.let { runCatching { it.parseAs<Flashvars>() }.getOrNull() }

        val videoList = mutableListOf<Video>()

        // 1. HLS streams
        flashvars?.mediaDefinitions
            ?.filter { it.format.equals("hls", ignoreCase = true) || it.videoUrl?.contains(".m3u8") == true }
            ?.mapNotNull { it.videoUrl }
            ?.filter(::isValidStreamUrl)
            ?.distinct()
            ?.forEach { hlsUrl ->
                try {
                    withContext(Dispatchers.IO) {
                        playlistUtils.extractFromHls(
                            playlistUrl = hlsUrl,
                            referer = "$baseUrl/",
                            videoNameGen = { quality -> "$quality (HLS)" },
                        )
                    }.let(videoList::addAll)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

        // 2. MP4 streams
        val mp4Definitions = flashvars?.mediaDefinitions.orEmpty()
            .filter { it.format.equals("mp4", ignoreCase = true) }

        for (def in mp4Definitions) {
            val url = def.videoUrl?.takeIf(::isValidStreamUrl) ?: continue
            if (url.contains("/video/get_media")) {
                val mediaList = try {
                    client.get(url, docHeaders).parseAs<List<MediaDefinition>>()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                for (media in mediaList) {
                    val directUrl = media.videoUrl?.takeIf(::isValidStreamUrl) ?: continue
                    videoList.add(mp4Video(directUrl, media.qualityString))
                }
            } else {
                videoList.add(mp4Video(url, def.qualityString))
            }
        }

        // 3. Fallback to meta tags
        if (videoList.isEmpty()) {
            val metaVideo = document.selectFirst(
                "meta[property=og:video:url], meta[property=og:video], meta[name=twitter:player:stream]",
            )?.attr("content")
            if (!metaVideo.isNullOrBlank() && isValidStreamUrl(metaVideo)) {
                videoList.add(Video(videoUrl = metaVideo, videoTitle = "Default (MP4)", headers = docHeaders))
            }
        }

        return videoList.distinctBy { it.videoUrl }
    }

    private fun mp4Video(url: String, qualityString: String?): Video {
        val quality = qualityString
            ?: RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.let { "${it}p" }
            ?: "MP4"
        return Video(videoUrl = url, videoTitle = "$quality (MP4)", headers = docHeaders)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { video ->
                    RESOLUTION_REGEX.find(video.videoTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                },
        )
    }

    // ============================= Utilities ==============================

    private fun parseVideoCards(elements: Elements): List<SAnime> = elements.mapNotNull { element ->
        val link = element.selectFirst("a[href*=/view_video.php]") ?: return@mapNotNull null
        val title = link.attr("title").ifBlank {
            element.selectFirst("span.title a, .thumbnailTitle, .vidTitleWrapper a")?.text().orEmpty()
        }.ifBlank {
            element.selectFirst("img")?.attr("alt").orEmpty()
        }.trim()
        if (title.isEmpty()) return@mapNotNull null

        val img = element.selectFirst("img")
        val thumb = img?.attr("data-src")?.ifEmpty { img.attr("data-thumb_url") }
            ?.ifEmpty { img.attr("data-mediumthumb") }
            ?.ifEmpty { img.attr("src") }
            ?.takeIf { !it.startsWith("data:") && !it.contains("blank.gif") }

        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            this.title = title
            thumbnail_url = thumb
        }
    }.distinctBy { it.url }

    private fun hasNextPage(document: Document): Boolean = document.selectFirst("li.page_next a, a.page_next, a[rel=next], ul.pagination li.next a") != null

    private fun isValidStreamUrl(url: String): Boolean = runCatching {
        val httpUrl = url.toHttpUrl()
        val host = httpUrl.host.lowercase()
        (httpUrl.scheme == "https" || httpUrl.scheme == "http") &&
            !host.equals("localhost") &&
            !host.startsWith("127.") &&
            !host.startsWith("10.") &&
            !host.startsWith("192.168.") &&
            !host.endsWith(".local") &&
            !isPrivateIpLiteral(host)
    }.getOrDefault(false)

    private fun isPrivateIpLiteral(host: String): Boolean {
        val literal = host.removePrefix("[").removeSuffix("]")
        if (!IP_LITERAL_REGEX.matches(literal)) return false
        val address = InetAddress.getByName(literal) // literal, so no DNS lookup
        return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            address.isAnyLocalAddress || address.isMulticastAddress
    }

    // ============================= Settings ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        PornhubFilters.SortFilter(),
        PornhubFilters.OrientationFilter(),
        PornhubFilters.QualityFilter(),
        PornhubFilters.DurationFilter(),
        PornhubFilters.ProductionFilter(),
        PornhubFilters.CategoryFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred Video Quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p", "240p"),
            entryValues = listOf("1080", "720", "480", "360", "240"),
        )
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_video_quality"
        private const val PREF_QUALITY_DEFAULT = "720"

        private val FLASHVARS_REGEX = Regex(
            """var\s+flashvars_\d+\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val RESOLUTION_REGEX = Regex("""(\d+)p""", RegexOption.IGNORE_CASE)
        private val IP_LITERAL_REGEX = Regex("""\d{1,3}(\.\d{1,3}){3}|[0-9a-fA-F]*:[0-9a-fA-F:.]*""")
    }
}
