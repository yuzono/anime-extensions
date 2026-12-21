package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import androidx.preference.PreferenceScreen
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class ZinkMovies :
    AniSource(),
    ConfigurableAnimeSource {

    // The site only lists its latest releases
    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    private val pixelDrainExtractor by lazy { PixelDrainExtractor() }

    // =============================== Browse ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing(pagePath("", page))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = "$baseUrl${pagePath("", page)}".toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
            return listing(url.toString())
        }
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.slug.orEmpty()
        val base = if (category.isEmpty()) "" else "/category/$category"
        return listing(pagePath(base, page))
    }

    override fun getFilterList() = getFilters()

    private fun pagePath(base: String, page: Int) = if (page > 1) "$base/page/$page/" else "$base/"

    private suspend fun listing(pathOrUrl: String): AnimesPage {
        val url = if (pathOrUrl.startsWith("http")) pathOrUrl else baseUrl + pathOrUrl
        // A page past the last one answers 404
        val document = client.get(url, ensureSuccess = false).use { response ->
            if (response.code == 404) return AnimesPage(emptyList(), false)
            if (!response.isSuccessful) throw Exception("HTTP error ${response.code}")
            response.asJsoup()
        }
        val animes = document.select("#moviesGridMain > a[href]").map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = cleanTitle(card.attr("title").ifEmpty { card.selectFirst(".poster-title")!!.text() })
                thumbnail_url = card.selectFirst(".poster-image img")?.imageUrl()
            }
        }
        val hasNextPage = document.selectFirst("nav.pagination a.next-btn") != null
        return AnimesPage(animes, hasNextPage)
    }

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodes(anime.url) else episodes,
        )
    }

    private fun Document.toAnimeDetails(anime: SAnime): SAnime {
        val post = selectFirst("article.post-content")!!
        val storyline = post.selectFirst(".movie-storyline")
        val info = storyline?.infoLines().orEmpty()
        fun field(label: String) = info.firstNotNullOfOrNull { line ->
            line.trimStart { !it.isLetter() }
                .takeIf { it.startsWith(label, ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim(' ', '-')
                ?.ifEmpty { null }
        }

        val rawTitle = post.selectFirst("h1.post-title")?.text()
        val synopsis = storyline?.select("h3")
            ?.firstOrNull { it.text().contains("Storyline", ignoreCase = true) }
            ?.nextElementSibling()
            ?.let { it.ownText().ifEmpty { it.text() } }
        val categories = post.select(".post-categories a.category-tag")
            .map { it.text() }
            .filterNot { QUALITY_REGEX.containsMatchIn(it) }
        val isSeries = post.select("a.file-dl-btn").any { it.text().contains("Episode", ignoreCase = true) }

        return SAnime.create().apply {
            url = anime.url
            title = rawTitle?.let(::cleanTitle) ?: anime.title
            thumbnail_url = storyline?.selectFirst("img")?.imageUrl() ?: anime.thumbnail_url
            genre = (field("Genre")?.split(',')?.map { it.trim() } ?: categories)
                .filter { it.isNotEmpty() }
                .joinToString()
                .ifEmpty { null }
            author = field("Director")
            artist = field("Stars")
            status = when {
                !isSeries -> SAnime.COMPLETED
                rawTitle.orEmpty().contains("Complete", ignoreCase = true) -> SAnime.COMPLETED
                rawTitle.orEmpty().contains("Added", ignoreCase = true) -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (!synopsis.isNullOrEmpty()) append(synopsis).append("\n\n")
                listOf("IMDb Rating", "Rated", "Country", "Language", "Released Year").forEach { label ->
                    field(label)?.let { append("$label: $it\n") }
                }
                if (rawTitle != null) append("\n").append(rawTitle)
            }.trim()
            initialized = true
        }
    }

    // Lines of the "Movie/Film Info" or "Series Info" block that follows its heading
    private fun Element.infoLines(): List<String> {
        val block = select("h3")
            .firstOrNull { it.text().contains("Info", ignoreCase = true) }
            ?.nextElementSibling()
            ?: return emptyList()
        val divs = block.select("> div")
        return if (divs.isNotEmpty()) {
            divs.map { it.text() }
        } else {
            block.html().split(LINE_BREAK_REGEX).map { Jsoup.parseBodyFragment(it).text() }
        }
    }

    // =============================== Episodes =============================

    private suspend fun Document.toEpisodes(path: String): List<SEpisode> {
        val buttons = downloadButtons()
        if (buttons.isEmpty()) {
            throw Exception("This post has no supported download links")
        }
        val date = DATE_FORMAT.tryParse(selectFirst(".post-date")?.text())
        val seasons = buttons.groupBy { it.season }
        // One page per season lists its episodes; the other qualities hold the same ones
        val numbers = seasons.entries.toList().parallelMapNotNull { (season, seasonButtons) ->
            val page = client.get(seasonButtons.first().url).asJsoup()
            val episodes = page.episodeBoxes().mapNotNull { it.episodeNumber() }.distinct()
            if (episodes.isEmpty()) null else season to episodes
        }

        if (numbers.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    url = path
                    name = "Movie"
                    episode_number = 1F
                    date_upload = date
                },
            )
        }

        val multiSeason = numbers.count { it.first != null } > 1
        // Across seasons the site restarts at 1, so number them in watch order instead
        return numbers
            .sortedBy { it.first ?: 0 }
            .flatMap { (season, episodes) -> episodes.sorted().map { season to it } }
            .mapIndexed { index, (season, number) ->
                SEpisode.create().apply {
                    url = "$path#${season ?: 0}-$number"
                    name = if (multiSeason && season != null) "Season $season Episode $number" else "Episode $number"
                    episode_number = if (multiSeason) index + 1F else number.toFloat()
                }
            }
            .reversed()
            .also { it.first().date_upload = date }
    }

    private class DownloadButton(val season: Int?, val label: String, val url: String)

    private fun Document.downloadButtons(): List<DownloadButton> {
        val buttons = select("article.post-content a.file-dl-btn[href]")
            .filterNot { it.text().contains("Zip", ignoreCase = true) }
            .map { button ->
                // Each quality has a heading that names its season on series
                var heading = (button.closest(".dl-btn-container") ?: button).previousElementSibling()
                while (heading != null && heading.tagName() != "h5") heading = heading.previousElementSibling()
                val season = heading?.text()?.let { SEASON_REGEX.find(it) }?.groupValues?.get(1)?.toIntOrNull()
                DownloadButton(season, button.text(), button.absUrl("href"))
            }
        // A heading without a season belongs to the post's only season
        val only = buttons.mapNotNull { it.season }.distinct().singleOrNull() ?: return buttons
        return buttons.map { if (it.season == null) DownloadButton(only, it.label, it.url) else it }
    }

    private fun Document.episodeBoxes() = select(".server-buttons .ep-download-box")

    private fun Element.episodeNumber() = selectFirst("h4")?.text()
        ?.let { EPISODE_REGEX.find(it) }
        ?.groupValues?.get(1)?.toIntOrNull()

    // =============================== Hosters ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val path = episode.url.substringBefore('#')
        val key = episode.url.substringAfter('#', "")
        val season = key.substringBefore('-').toIntOrNull()?.takeIf { it > 0 }
        val number = key.substringAfter('-', "").toIntOrNull()

        val buttons = client.get(baseUrl + path).asJsoup().downloadButtons()
            .filter { number == null || it.season == season }
        val files = buttons.parallelCatchingFlatMap { button ->
            val page = client.get(button.url).asJsoup()
            if (number == null) {
                page.select(".server-buttons a[href]")
                    .filter { it.closest(".ep-download-box") == null }
                    .mapNotNull { it.toFileLink(button.label) }
            } else {
                val box = page.episodeBoxes().firstOrNull { it.episodeNumber() == number } ?: return@parallelCatchingFlatMap emptyList()
                val label = box.selectFirst("h4")!!.text().substringAfter('–').trim().ifEmpty { button.label }
                box.select("a[href]").mapNotNull { it.toFileLink(label) }
            }
        }

        val hubCloud = files.filter { it.server == SERVER_HUBCLOUD }
        val gdFlix = files.filter { it.server == SERVER_GDFLIX }
        val preferGdFlix = hubCloud.isEmpty() || preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) == SERVER_GDFLIX
        val hosters = listOfNotNull(
            hubCloud.takeIf { it.isNotEmpty() }?.let {
                Hoster(hosterName = SERVER_HUBCLOUD, internalData = it.toJsonString())
            },
            gdFlix.takeIf { it.isNotEmpty() }?.let { links ->
                Hoster(
                    hosterName = SERVER_GDFLIX,
                    videoList = links.map { link ->
                        Video(
                            videoTitle = "$SERVER_GDFLIX - ${link.label}",
                            resolution = link.label.resolution(),
                            internalData = link.url,
                            initialized = false,
                        )
                    }
                        // Anikku only auto-plays lazy videos marked preferred, trying them in order
                        .sortVideos()
                        .map { it.copy(preferred = preferGdFlix) },
                )
            },
        )
        if (hosters.isEmpty() && buttons.isEmpty()) {
            throw Exception("This post has no supported download links")
        }
        return hosters
    }

    private fun Element.toFileLink(label: String): FileLink? {
        val url = absUrl("href").ifEmpty { return null }
        val server = when {
            text().contains(SERVER_GDFLIX, ignoreCase = true) -> SERVER_GDFLIX
            text().contains(SERVER_HUBCLOUD, ignoreCase = true) || "hubcloud" in url -> SERVER_HUBCLOUD
            else -> return null
        }
        return FileLink(server, label, url)
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        hoster.videoList?.let { return it }
        return hoster.internalData.parseAs<List<FileLink>>().parallelCatchingFlatMap { link ->
            val prefix = "$SERVER_HUBCLOUD - ${link.label} - "
            mirrors(link.url).flatMap { mirror ->
                val host = mirror.url.toHttpUrlOrNull()?.host.orEmpty()
                when {
                    host.contains("pixeldrain") -> pixelDrainExtractor.videosFromUrl(mirror.url, prefix)
                    // Presigned Cloudflare R2 file, valid for a few hours
                    host.endsWith(".r2.cloudflarestorage.com") -> listOf(Video(videoUrl = mirror.url, videoTitle = "${prefix}FSL"))
                    else -> emptyList()
                }
            }.map { it.copy(resolution = link.label.resolution(), initialized = true) }
        }
    }

    // The site resolves a HubCloud page to its download mirrors for its own buttons
    private suspend fun mirrors(hubCloudUrl: String): List<Mirror> {
        val body = FormBody.Builder()
            .add("action", "md_resolve_hubcloud")
            .add("url", hubCloudUrl)
            .build()
        val response = client.post("$baseUrl/wp-admin/admin-ajax.php", headers, body).parseAs<MirrorResponse>()
        if (!response.success) return emptyList()
        return response.data?.parseAs<MirrorData>()?.links.orEmpty()
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized || video.internalData.isEmpty()) return video

        val instantUrl = client.get(video.internalData, CacheControl.FORCE_NETWORK).asJsoup()
            .select("a[href]")
            .firstOrNull { it.text().contains("Instant DL", ignoreCase = true) }
            ?.absUrl("href")
            ?.ifEmpty { null }
            ?: return null
        val location = noRedirectClient.get(instantUrl, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.header("Location") }
            ?.toHttpUrlOrNull()
            ?: return null
        // Either the file itself or a player page that carries it in "url"
        val fileUrl = location.queryParameter("url")?.toHttpUrlOrNull() ?: location
        if (fileUrl.encodedPath == "/invalid-link") return null

        val playable = client.get(fileUrl, headers.newBuilder().set("Range", "bytes=0-0").build(), CacheControl.FORCE_NETWORK, ensureSuccess = false)
            // GDFlix sends Instant DL to an HTML page while it is down for maintenance
            .use { it.isSuccessful && it.body.contentType()?.type != "text" }
        if (!playable) return null
        return video.copy(videoUrl = fileUrl.toString(), initialized = true)
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName == server }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return sortedWith(
            compareByDescending<Video> { it.resolution == quality }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================= Utilities ==============================

    private fun Element.imageUrl(): String? = absUrl("data-lazy-src").ifEmpty { null }
        ?: absUrl("src").takeUnless { it.isEmpty() || it.startsWith("data:") }

    private fun String.resolution(): Int? = when {
        contains("4K", ignoreCase = true) -> 2160
        else -> QUALITY_REGEX.find(this)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun cleanTitle(raw: String): String {
        val title = raw.trim()
            .replace(DOWNLOAD_PREFIX_REGEX, "")
            .replace(LEADING_TAGS_REGEX, "")
        val end = TITLE_END_REGEX.find(title)?.range?.first ?: title.length
        return title.substring(0, end).trimEnd(' ', '–', '-', ':', '|', ',').ifEmpty { raw.trim() }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val SERVER_HUBCLOUD = "HubCloud"
        private const val SERVER_GDFLIX = "GDFlix"
        private val SERVERS = listOf(SERVER_HUBCLOUD, SERVER_GDFLIX)
        private val QUALITIES = listOf("2160", "1080", "720", "480")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = SERVER_HUBCLOUD
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p\b""", RegexOption.IGNORE_CASE)
        private val SEASON_REGEX = Regex("""Season\s*0*(\d+)""", RegexOption.IGNORE_CASE)
        private val EPISODE_REGEX = Regex("""(?:Episode|\bEp\.?|(?<![a-z])E)\s*0*(\d+)""", RegexOption.IGNORE_CASE)
        private val LINE_BREAK_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val DOWNLOAD_PREFIX_REGEX = Regex("""^Download\s+""", RegexOption.IGNORE_CASE)
        private val LEADING_TAGS_REGEX = Regex("""^(?:\[[^\]]*\]\s*)+""")
        private val TITLE_END_REGEX = Regex(
            """\s*(?:\[|\{|\||(?:ORG-)?(?:Dual|Multi|Mutli|Triple)[- ]?Audio|\b\d{3,4}p\b|\bWEB-?(?:DL|Rip)\b|\bBlu-?Ray\b|\b(?:HQ-)?HD(?:TC|CAM|Rip|TS)\b|\bAMZN\b|\bWEB Series\b|\bHindi\b)""",
            RegexOption.IGNORE_CASE,
        )

        private val DATE_FORMAT = SimpleDateFormat("MMM d, yyyy", Locale.ENGLISH)
    }
}
