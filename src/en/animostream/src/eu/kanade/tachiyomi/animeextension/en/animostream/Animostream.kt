package eu.kanade.tachiyomi.animeextension.en.animostream

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.animeextension.en.animostream.extractors.AbyssExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Animostream :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds)

    private val refererHeaders: Headers
        get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // Listings load further posts from the `data-load` url of the previous page, so it is kept per listing and page.
    private val nextPageUrls = ConcurrentHashMap<String, HttpUrl>()

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing("$baseUrl/".toHttpUrl(), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .build()
        } else {
            val label = filters.firstInstanceOrNull<LetterFilter>()?.label
                ?: filters.firstInstanceOrNull<GenreFilter>()?.label
            if (label == null) {
                "$baseUrl/".toHttpUrl()
            } else {
                "$baseUrl/search/label".toHttpUrl().newBuilder()
                    .addPathSegment(label)
                    .build()
            }
        }
        return getListing(url, page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filter selections"),
        AnimeFilter.Header("A letter takes precedence over a genre"),
        GenreFilter(),
        LetterFilter(),
    )

    private suspend fun getListing(firstPage: HttpUrl, page: Int): AnimesPage {
        val listing = "$firstPage#"
        val url = if (page == 1) firstPage else nextPageUrls[listing + page] ?: return AnimesPage(emptyList(), false)
        val document = client.get(url).use { it.asJsoup() }

        val animes = document.select("article.blog-post").mapNotNull { element ->
            val link = element.selectFirst("a.entry-title-link, .entry-title a") ?: return@mapNotNull null
            val title = link.text().ifEmpty { link.attr("title") }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val href = link.absUrl("href").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(href)
                thumbnail_url = element.selectFirst("span.entry-thumb")?.absUrl("data-image")
                    ?.ifEmpty { null }
                    ?.let(::upgradeImageQuality)
            }
        }.distinctBy { it.url }

        val nextUrl = document.selectFirst("a.blog-pager-older-link[data-load]")?.absUrl("data-load")?.toHttpUrlOrNull()
        // Replace the paging of a listing only once its first page has loaded again.
        if (page == 1) nextPageUrls.keys.removeAll { it.startsWith(listing) }
        if (nextUrl != null) nextPageUrls[listing + (page + 1)] = nextUrl else nextPageUrls.remove(listing + (page + 1))
        return AnimesPage(animes, nextUrl != null)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get(baseUrl + anime.url).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime, fetchLabels(anime.url)) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime.url) else episodes,
        )
    }

    // Post pages show a single label at most; the feed lists them all.
    private suspend fun fetchLabels(path: String): List<String> {
        val url = "$baseUrl/feeds/posts/default".toHttpUrl().newBuilder()
            .addQueryParameter("alt", "json")
            .addQueryParameter("max-results", "1")
            .addQueryParameter("path", path.substringBefore('#').substringBefore('?'))
            .build()
        return client.get(url, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) return emptyList()
            response.parseAs<FeedDto>().feed.entry.flatMap { it.category }.map { it.term }
        }
    }

    private fun parseDetails(document: Document, anime: SAnime, labels: List<String>): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.entry-title")?.text()?.ifEmpty { null } ?: anime.title
        thumbnail_url = document.selectFirst("img#mainPoster, img.home-only-image")?.absUrl("src")?.ifEmpty { null }
            ?.let(::upgradeImageQuality)
            ?: document.selectFirst("meta[property=og:image]")?.absUrl("content")?.ifEmpty { null }
            ?: anime.thumbnail_url
        genre = labels.filter { it.length > 1 && it !in NON_GENRE_LABELS }.distinct().joinToString().ifEmpty { null }
        val info = document.selectFirst(".post-body > div[style*=display:none], .post-body > div[style*=display: none]")
            ?.text()
            ?.ifEmpty { null }
        description = info
        val infoLower = info?.lowercase().orEmpty()
        status = when {
            COMPLETE_REGEX.containsMatchIn(infoLower) -> SAnime.COMPLETED
            document.animeSeasons().isEmpty() && document.movieLinks().isNotEmpty() -> SAnime.COMPLETED
            "added" in infoLower || "ongoing" in infoLower -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    private fun parseEpisodes(document: Document, path: String): List<SEpisode> {
        val seasons = document.animeSeasons()
        if (seasons.isNotEmpty()) {
            val multiSeason = seasons.size > 1
            var count = 0
            return seasons.flatMap { season ->
                (0 until season.episodeCount).map { index ->
                    count++
                    val label = season.episodeLabel(index)
                    SEpisode.create().apply {
                        url = "$path#season=${season.key}&ep=$index"
                        name = if (multiSeason) "${season.number?.let { "Season $it" } ?: season.key} Episode $label" else "Episode $label"
                        episode_number = if (multiSeason) count.toFloat() else label.toFloatOrNull() ?: (index + 1).toFloat()
                        scanlator = season.links(index).languages()
                    }
                }
            }.reversed()
        }

        val movieLinks = document.movieLinks()
        if (movieLinks.isEmpty()) return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = "$path#movie"
                name = "Full Movie"
                episode_number = 1F
                scanlator = movieLinks.languages()
            },
        )
    }

    private fun List<PlayerLink>.languages(): String? = mapNotNull { it.language }.distinct().joinToString().ifEmpty { null }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val path = episode.url.substringBefore('#')
        val params = episode.url.substringAfter('#', "")
            .split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val document = client.get(baseUrl + path).use { it.asJsoup() }

        val links = if ("season" in params) {
            val index = params["ep"]?.toIntOrNull() ?: return emptyList()
            document.animeSeasons().firstOrNull { it.key == params["season"] }?.links(index).orEmpty()
        } else {
            document.movieLinks()
        }

        // An embed listed under several languages serves them all, so it is one hoster named after each.
        return links.groupBy { it.url }.map { (url, sameUrl) ->
            val server = serverName(url) ?: sameUrl.firstNotNullOfOrNull { it.server } ?: "Server"
            Hoster(
                hosterUrl = url,
                hosterName = sameUrl.languages()?.let { "$it - $server" } ?: server,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        val videos = when {
            host.isAbyss() -> abyssExtractor.videosFromUrl(url, referer = "$baseUrl/")
            host.isStreamWish() -> StreamWishExtractor(client, refererHeaders).videosFromUrl(url, prefix = "StreamWish")
            "streamtape" in host -> streamTapeExtractor.videosFromUrl(url)
            "dood" in host -> doodExtractor.videosFromUrl(url)
            "filemoon" in host -> filemoonExtractor.videosFromUrl(url, prefix = "FileMoon - ")
            else -> universalExtractor.videosFromUrl(url, refererHeaders)
        }
        return videos.sortVideos()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    private fun Document.playerScripts(): List<String> = select(".post-body script").map { it.data() }

    private fun Document.scriptMatch(regex: Regex): String? = playerScripts().firstNotNullOfOrNull { regex.find(it) }?.groupValues?.get(1)

    private fun Document.animeSeasons(): List<SeasonData> = scriptMatch(ANIME_DATA_REGEX)?.let(::parseAnimeData).orEmpty()

    private fun Document.movieLinks(): List<PlayerLink> {
        scriptMatch(MEDIA_DATA_REGEX)
            ?.parseAs<Map<String, MediaLanguageDto>>()
            ?.let { languages ->
                return languages.values.flatMap { language ->
                    language.servers.values.mapNotNull { server ->
                        server.link.takeIf { it.isNotBlank() }?.let { PlayerLink(language.name, server.name, it) }
                    }
                }
            }

        return playerScripts().flatMap { LINK_VAR_REGEX.findAll(it) }.map { match ->
            PlayerLink(null, match.groupValues[1].removeSuffix("Link").replaceFirstChar(Char::uppercase), match.groupValues[2])
        }
    }

    private fun serverName(url: String): String? {
        val host = url.toHttpUrlOrNull()?.host ?: return null
        return when {
            host.isAbyss() -> "Abyss"
            host.isStreamWish() -> "StreamWish"
            "streamtape" in host -> "StreamTape"
            "dood" in host -> "DoodStream"
            "filemoon" in host -> "FileMoon"
            else -> host.removePrefix("www.")
        }
    }

    private fun String.isAbyss() = ABYSS_HOSTS.any { this == it || endsWith(".$it") }

    private fun String.isStreamWish() = STREAMWISH_HOSTS.any { it in this }

    private fun upgradeImageQuality(url: String): String = IMAGE_SIZE_REGEX.replace(url) { if (it.value.startsWith('/')) "/s1600/" else "=s1600" }

    companion object {
        private val ANIME_DATA_REGEX = Regex("""var\s+animeData\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        private val MEDIA_DATA_REGEX = Regex("""var\s+mediaData\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        private val LINK_VAR_REGEX = Regex("""var\s+(\w+Link)\s*=\s*["'](https?://[^"']+)["']""")
        private val IMAGE_SIZE_REGEX = Regex("""/(?:w\d+-h\d+|s\d+)[^/]*/|=(?:w\d+-h\d+|s\d+)[^/=]*$""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val COMPLETE_REGEX = Regex("""\bcompleted?\b""")

        private val NON_GENRE_LABELS = setOf(
            "Series",
            "Movies",
            "Trending",
            "Trending Movies",
            "Top Airing",
            "Recent Airing",
            "Most Popular",
            "Most Favourite",
        )

        private val STREAMWISH_HOSTS = listOf("morencius", "streamwish", "niramirus", "medixiru")

        private val ABYSS_HOSTS = listOf("abyssplayer.com", "abysscdn.com", "short.icu", "embedplayabyss.top")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p")
    }
}
