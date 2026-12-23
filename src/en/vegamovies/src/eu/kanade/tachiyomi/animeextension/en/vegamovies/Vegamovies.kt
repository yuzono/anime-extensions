package eu.kanade.tachiyomi.animeextension.en.vegamovies

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

@Source
abstract class Vegamovies :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    private val preferredServer get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listingPage("", page)

    private suspend fun listingPage(path: String, page: Int): AnimesPage {
        val base = if (path.isEmpty()) baseUrl else "$baseUrl/$path"
        val url = if (page == 1) "$base/" else "$base/page/$page/"
        val document = client.get(url).asJsoup()
        val hasNextPage = document.selectFirst(".wp-pagenavi a[href$='/page/${page + 1}/']") != null
        return AnimesPage(document.animeList(), hasNextPage)
    }

    private fun Document.animeList(): List<SAnime> = select("article.post-item").mapNotNull { element ->
        val link = element.selectFirst(".entry-title a") ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = link.text()
            thumbnail_url = element.selectFirst("img.blog-picture")?.absUrl("src")
        }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return listingPage(filters.listingPath().orEmpty(), page)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("do", "search")
            .addQueryParameter("subaction", "search")
            .addQueryParameter("story", query)
            .apply {
                if (page > 1) {
                    addQueryParameter("search_start", page.toString())
                    addQueryParameter("result_from", ((page - 1) * SEARCH_PAGE_SIZE + 1).toString())
                }
            }
            .build()
        val document = client.get(url).asJsoup()
        // DLE pages its results with javascript:list_submit(<page>) links
        val hasNextPage = document.selectFirst("a[onclick*='list_submit(${page + 1})']") != null
        return AnimesPage(document.animeList(), hasNextPage)
    }

    override fun getFilterList() = filterList()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime.url) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        val content = document.selectFirst("div.entry-content")
        val info = content?.selectFirst("p:has(strong:contains(Release Year))")

        url = anime.url
        title = document.selectFirst("h1.entry-title")?.text() ?: anime.title
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotEmpty() }
            ?: anime.thumbnail_url
        genre = info?.infoValue("Genres")?.split(',')?.joinToString { it.trim() }
        author = info?.infoValue("Director")
        artist = info?.infoValue("Cast")
        status = when {
            !SEASON_REGEX.containsMatchIn(title) -> SAnime.COMPLETED
            title.contains("Added", ignoreCase = true) -> SAnime.ONGOING
            COMPLETE_REGEX.containsMatchIn(title) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            val synopsis = content?.select("h3:contains(SYNOPSIS) + p, h3:contains(PLOT) + p")?.firstOrNull()?.text()
                ?: content?.ownText()
            synopsis?.takeIf { it.isNotEmpty() }?.let { append(it).append("\n\n") }
            INFO_LABELS.forEach { label ->
                info?.infoValue(label)?.let { append("$label: $it\n") }
            }
        }.trim().ifEmpty { null }
    }

    /** The text after a `<strong>Label:</strong>` up to the next line break. */
    private fun Element.infoValue(label: String): String? {
        val strong = select("strong").firstOrNull {
            it.text().trimEnd(':', ' ').equals(label, ignoreCase = true)
        } ?: return null
        val value = buildString {
            var node = strong.nextSibling()
            while (node != null && !(node is Element && node.tagName() == "br")) {
                append(if (node is TextNode) node.text() else (node as? Element)?.text().orEmpty())
                node = node.nextSibling()
            }
        }
        return value.trim().trimStart(':', '-', ' ').trim().takeIf { it.isNotEmpty() }
    }

    // ============================== Episodes ==============================

    private suspend fun parseEpisodes(document: Document, path: String): List<SEpisode> {
        val links = document.downloadLinks()
        val landings = fetchLandings(links)
        val keys = landings.flatMap { it.page.episodeSections().map { section -> section.first } }
            .distinct()
            .ifEmpty {
                // A season with no per-episode downloads (captcha-only links)
                if (SEASON_REGEX.containsMatchIn(document.postTitle())) {
                    tryOrNull { playerEpisodes(document) }.orEmpty().map { it.toString() }
                } else {
                    emptyList()
                }
            }

        if (keys.isEmpty()) {
            // Without any download page, a series can't be told from a movie
            if (landings.isEmpty() && links.any { it.isLanding } && links.none { it.isFastDl }) {
                throw Exception("Could not load the download pages")
            }
            return listOf(
                SEpisode.create().apply {
                    name = "Movie"
                    episode_number = 1f
                    url = path
                },
            )
        }

        return keys.map { key ->
            val numbers = key.split('-').mapNotNull { it.toIntOrNull() }
            SEpisode.create().apply {
                name = when {
                    key == ALL_EPISODES -> "All episodes"
                    numbers.size > 1 -> "Episodes ${numbers.first()}-${numbers.last()}"
                    else -> "Episode $key"
                }
                episode_number = numbers.lastOrNull()?.toFloat() ?: 0f
                url = "$path#$key"
            }
        }.sortedByDescending { it.episode_number }
    }

    private suspend fun playerEpisodes(document: Document): List<Int>? {
        val tree = fetchPlayer(document)?.tree ?: return null
        val season = tree.seasonFolder(document.postTitle()) ?: return null
        return season.mapNotNull { it["episode"]?.stringOrNull?.toIntOrNull() }
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val path = episode.url.substringBefore('#')
        val key = episode.url.substringAfter('#', "").ifEmpty { null }
        val document = client.get(baseUrl + path).asJsoup()
        val links = document.downloadLinks()

        val hosters = coroutineScope {
            val direct = async { directVideos(links, key) }
            val player = async { tryOrNull { playerHosters(document, key?.toIntOrNull()) }.orEmpty() }
            val players = player.await().let { players ->
                if (players.isEmpty() || preferredServer != SERVER_PLAYER) return@let players
                // Loaded here so that a dead player still falls back to G-Direct
                players.map { hoster ->
                    async {
                        tryOrNull { fetchVideoList(hoster) }?.ifEmpty { null }
                            ?.let { Hoster(hosterName = hoster.hosterName, videoList = it) }
                    }
                }.awaitAll().filterNotNull()
            }
            // Anikku only starts, or falls back to, a lazy video that is marked preferred
            val preferDirect = players.none { it.videoList != null }
            val videos = direct.await().map { it.copy(preferred = preferDirect) }
            val directHoster = if (videos.isEmpty()) null else Hoster(hosterName = SERVER_DIRECT, videoList = videos)
            listOfNotNull(directHoster) + players
        }
        if (hosters.isEmpty() && links.isNotEmpty() && links.all { it.url.contains("vgmlinks") }) {
            throw Exception("Only VGMLinks downloads, which need a captcha, are available")
        }
        return hosters
    }

    private suspend fun directVideos(links: List<DownloadLink>, key: String?): List<Video> {
        val direct = if (key == null) links.filter { it.isFastDl } else emptyList()
        val fromLandings = fetchLandings(links).flatMap { landing ->
            val anchors = if (key == null) {
                landing.page.select("a[href*=fast-dl]")
            } else {
                landing.page.episodeSections().firstOrNull { it.first == key }?.second
                    ?.select("a[href*=fast-dl]")
                    .orEmpty()
            }
            // The post gives the size of the whole season, not of one episode
            val size = if (key == null) landing.link.size else ""
            anchors.map { DownloadLink(landing.link.quality, size, it.absUrl("href")) }
        }

        return (direct + fromLandings).distinctBy { it.url }.map { file ->
            Video(
                videoTitle = listOf(SERVER_DIRECT, file.quality, file.size).filter { it.isNotEmpty() }.joinToString(" - "),
                resolution = file.quality.removeSuffix("p").toIntOrNull(),
                internalData = file.url,
                initialized = false,
            )
        }
    }

    private suspend fun playerHosters(document: Document, number: Int?): List<Hoster> {
        val player = fetchPlayer(document) ?: return emptyList()
        val tree = player.tree
        val tracks = if (tree.any { it["folder"] != null }) {
            // Episode packs have no single episode in the player
            if (number == null) return emptyList()
            tree.seasonFolder(document.postTitle())
                ?.firstOrNull { it["episode"]?.stringOrNull?.toIntOrNull() == number }
                ?.get("folder")?.objects()
                .orEmpty()
        } else {
            tree
        }

        return tracks.mapNotNull { track ->
            val file = track["file"]?.stringOrNull?.removePrefix("~")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val language = track["title"]?.stringOrNull.orEmpty()
            val data = PlayerTrack(
                playlistUrl = "https://${player.config.href}/playlist/$file.txt",
                key = player.config.key,
                referer = player.referer,
                language = language,
            )
            Hoster(
                hosterName = listOf(SERVER_PLAYER, language).filter { it.isNotEmpty() }.joinToString(" - "),
                internalData = data.toJsonString(),
            )
        }
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        hoster.videoList?.let { return it }
        val track = hoster.internalData.parseAs<PlayerTrack>()
        val playlistUrl = client.post(track.playlistUrl, playerHeaders(track.referer, track.key), FormBody.Builder().build())
            .use { it.body.string() }
            .trim()
            .takeIf { it.toHttpUrlOrNull() != null }
            ?: return emptyList()

        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(
                playlistUrl,
                referer = track.referer,
                videoNameGen = { quality -> listOf(SERVER_PLAYER, track.language, quality).filter { it.isNotEmpty() }.joinToString(" - ") },
            )
        }
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized || video.internalData.isEmpty()) return video

        val pageUrl = video.internalData
        val button = client.get(pageUrl, CacheControl.FORCE_NETWORK).asJsoup()
            .selectFirst("a#download-button")?.absUrl("href")
            ?.toHttpUrlOrNull()
            ?: return null
        val prepareUrl = button.newBuilder().addQueryParameter("prepare", "1").build()
        val jsonHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", pageUrl)
            .build()
        val file = client.get(prepareUrl, jsonHeaders, CacheControl.FORCE_NETWORK).parseAs<FastDlFile>()
        val fileUrl = file.url?.takeIf { file.ok && it.toHttpUrlOrNull() != null } ?: return null
        // Files served from Google's cache can answer 400 to everyone but the download server
        val playable = client.get(fileUrl, headers.newBuilder().set("Range", "bytes=0-0").build(), CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.isSuccessful }
        if (!playable) return null

        return video.copy(videoUrl = fileUrl, headers = headers, initialized = true)
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferredServer
        return sortedByDescending { it.hosterName.startsWith(server) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Utilities ==============================

    private class DownloadLink(val quality: String, val size: String, val url: String) {
        val isFastDl get() = url.toHttpUrlOrNull()?.host?.contains("fast-dl") == true
        val isLanding get() = url.toHttpUrlOrNull()?.host?.contains("nexdrive") == true
    }

    private class Landing(val link: DownloadLink, val page: Document)

    private fun Document.postTitle(): String = selectFirst("h1.entry-title")?.text().orEmpty()

    /** The post's download buttons, each with the quality of the heading above it. */
    private fun Document.downloadLinks(): List<DownloadLink> {
        var quality = ""
        // Older posts close the div early, leaving their G-Direct block after it
        return select(DOWNLOAD_HEADINGS).mapNotNull { heading ->
            val anchor = heading.selectFirst("a[href]")
            if (anchor == null) {
                QUALITY_REGEX.find(heading.text())?.let { quality = it.value.lowercase() }
                return@mapNotNull null
            }
            val size = SIZE_REGEX.find(anchor.text())?.value?.replace(" ", "").orEmpty()
            DownloadLink(quality, size, anchor.absUrl("href"))
        }
    }

    private suspend fun fetchLandings(links: List<DownloadLink>): List<Landing> = coroutineScope {
        links.filter { it.isLanding }.distinctBy { it.url }.map { link ->
            async { tryOrNull { Landing(link, client.get(link.url).asJsoup()) } }
        }.awaitAll().filterNotNull()
    }

    /**
     * The episode sections of a download page, as (key, section): the key is the episode number,
     * "first-last" for a range of episodes, or [ALL_EPISODES].
     */
    private fun Document.episodeSections(): List<Pair<String, Element>> = select("section.episode").mapNotNull { section ->
        val title = section.selectFirst(".ep-title")?.text() ?: return@mapNotNull null
        val numbers = (EPISODE_REGEX.find(title) ?: STANDALONE_NUMBER_REGEX.find(title))
            ?.groupValues?.drop(1)
            ?.mapNotNull { it.toIntOrNull()?.toString() }
            .orEmpty()
        val key = when {
            numbers.isNotEmpty() -> numbers.distinct().joinToString("-")
            title.contains("all", ignoreCase = true) -> ALL_EPISODES
            else -> return@mapNotNull null
        }
        key to section
    }

    private class Player(val config: PlayerConfig, val referer: String, val tree: List<JsonObject>)

    /** The HDVB player of the post's IMDb id: its config and its playlist tree. */
    private suspend fun fetchPlayer(document: Document): Player? {
        val script = document.selectFirst("script:containsData(IndStreamPlayerConfigs)")?.data() ?: return null
        val imdbId = IMDB_REGEX.find(script)?.groupValues?.get(1) ?: return null
        val playerJs = document.selectFirst("script[src*=player.js]")?.absUrl("src")?.takeIf { it.isNotEmpty() } ?: return null
        val domain = client.get(playerJs).use { PLAYER_DOMAIN_REGEX.find(it.body.string())?.groupValues?.get(1) }
            ?.trimEnd('/')
            ?: return null

        val pageHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        val page = client.get("$domain/play/$imdbId", pageHeaders, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) return null
            response.body.string()
        }
        val config = PLAYER_CONFIG_REGEX.find(page)?.groupValues?.get(1)?.parseAs<PlayerConfig>() ?: return null
        val playlistUrl = if (config.file.startsWith("http")) config.file else "https://${config.href}${config.file}"

        val tree = client.post(playlistUrl, playerHeaders("$domain/", config.key), FormBody.Builder().build())
            .parseAs<JsonElement>()
            .objects()
        return Player(config, "$domain/", tree)
    }

    private fun playerHeaders(referer: String, key: String) = headers.newBuilder()
        .set("Referer", referer)
        .set("X-CSRF-TOKEN", key)
        .build()

    /** The episodes of the season this post is about, or of the only season. */
    private fun List<JsonObject>.seasonFolder(postTitle: String): List<JsonObject>? {
        val number = SEASON_REGEX.find(postTitle)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }?.toIntOrNull()
        val season = firstOrNull { it["id"]?.stringOrNull?.toIntOrNull() == number }
            ?: singleOrNull().takeIf { number == null }
        return season?.get("folder")?.objects()
    }

    /** The objects of a JSON array; the player's folders also hold stray non-object entries. */
    private fun JsonElement.objects(): List<JsonObject> = jsonArray.filterIsInstance<JsonObject>()

    private inline fun <T> tryOrNull(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = listOf(SERVER_DIRECT, SERVER_PLAYER),
            entryValues = listOf(SERVER_DIRECT, SERVER_PLAYER),
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p"),
            entryValues = listOf("1080p", "720p", "480p"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val SEARCH_PAGE_SIZE = 25

        private const val SERVER_DIRECT = "G-Direct"
        private const val SERVER_PLAYER = "HDVB"

        private val INFO_LABELS = listOf("IMDb Rating", "Release Year", "Language", "Quality", "Size")

        private val SEASON_REGEX = Regex("""\bSeason\s*(\d+)|\bS(\d{1,2})\b""", RegexOption.IGNORE_CASE)
        private val EPISODE_REGEX = Regex("""\bEp(?:isodes?)?[\s:.-]*(\d{1,4})\b(?:\s*(?:to|-|–|&)\s*(\d{1,4})\b)?""", RegexOption.IGNORE_CASE)
        private val STANDALONE_NUMBER_REGEX = Regex("""\b(\d{1,4})\b""")
        private val COMPLETE_REGEX = Regex("""\bcomplete\b|all episodes""", RegexOption.IGNORE_CASE)
        private const val ALL_EPISODES = "all"
        private const val DOWNLOAD_HEADINGS = "div.download-links-div h3, div.download-links-div h5, " +
            "div.download-links-div ~ h3, div.download-links-div ~ h5"
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
        private val SIZE_REGEX = Regex("""[\d.]+\s*[MG]B""", RegexOption.IGNORE_CASE)
        private val IMDB_REGEX = Regex("""src\s*:\s*['"](tt\d+)['"]""")
        private val PLAYER_DOMAIN_REGEX = Regex("""AwsIndStreamDomain\s*=\s*['"]([^'"]+)['"]""")
        private val PLAYER_CONFIG_REGEX = Regex("""(?:p3\s*=\s*|HDVBPlayer\()(\{.+?\})\s*\)?;""", RegexOption.DOT_MATCHES_ALL)

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = SERVER_DIRECT
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
    }
}
