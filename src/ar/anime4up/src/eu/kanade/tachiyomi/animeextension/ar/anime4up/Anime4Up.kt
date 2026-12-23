package eu.kanade.tachiyomi.animeextension.ar.anime4up

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.gdriveplayerextractor.GdrivePlayerExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.ar.anime4up.extractors.SharedExtractor
import eu.kanade.tachiyomi.animeextension.ar.anime4up.extractors.VidYardExtractor
import eu.kanade.tachiyomi.animeextension.ar.anime4up.extractors.VnxPlayerExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Anime4Up :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/$ANIME_LIST_PATH/page/$page/")
        .useAsJsoup()
        .toAnimesPage()

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select(ANIME_SELECTOR).map(::animeFromElement)
        val hasNextPage = selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        element.selectFirst("img")!!.run {
            thumbnail_url = absUrl("src")
            title = attr("alt")
        }
        setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
    }

    // =============================== Search ===============================
    override fun getFilterList() = Anime4UpFilters.FILTER_LIST

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("search_param", "animes")
                .addQueryParameter("s", query)
                .build()
        } else {
            val path = with(Anime4UpFilters.getSearchParameters(filters)) {
                when {
                    genre.isNotBlank() -> "anime-genre/${genre.removeSuffix("/")}"
                    type.isNotBlank() -> "anime-type/$type"
                    else -> throw Exception("اختر فلتر")
                }
            }
            "$baseUrl/$path/".toHttpUrl().newBuilder()
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build()
        }
        return client.get(url).useAsJsoup().toAnimesPage()
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}", CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) fetchEpisodeList(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime) = SAnime.create().apply {
        val doc = document // Shortcut

        url = anime.url
        thumbnail_url = doc.selectFirst("img.thumbnail")!!.attr("src")
        title = doc.selectFirst("h1.anime-details-title")!!.text()
        // Genres + useful info
        genre = doc.select("ul.anime-genres > li > a, div.anime-info > a").eachText().joinToString()

        description = buildString {
            // Additional info
            doc.select("div.anime-info").eachText().forEach {
                append("$it\n")
            }
            // Description
            doc.selectFirst("p.anime-story")?.text()?.also {
                append("\n$it")
            }
        }

        doc.selectFirst("div.anime-info:contains(حالة الأنمي)")?.text()?.also {
            status = when {
                it.contains("يعرض الان", true) -> SAnime.ONGOING
                it.contains("مكتمل", true) -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================
    // Newest first, split over pages of 48
    private suspend fun fetchEpisodeList(document: Document): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val visited = mutableSetOf(document.location())
        var page: Document? = document
        while (page != null) {
            page.select(EPISODE_SELECTOR).mapTo(episodes, ::episodeFromElement)
            page = page.selectFirst(NEXT_PAGE_SELECTOR)?.absUrl("href")
                ?.takeIf { it.isNotEmpty() && visited.add(it) }
                ?.let { client.get(it, CacheControl.FORCE_NETWORK).useAsJsoup() }
        }
        return episodes
    }

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        name = element.text()
        episode_number = name.substringAfterLast(" ").toFloatOrNull() ?: 0F
    }

    // ============================ Video Links =============================
    @Serializable
    class ServerLink(val play: String)

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = "$baseUrl${episode.url}"
        val document = client.get(episodeUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val episodeId = document.select("script:containsData(episodeId)")
            .firstNotNullOfOrNull { EPISODE_ID_REGEX.find(it.data())?.groupValues?.get(1) }
            ?: throw Exception("Episode id not found")

        // The page lists opaque server ids; each one resolves to its embed url
        val resolveUrl = episodeUrl.toHttpUrl().newBuilder()
            .addQueryParameter("a4sl_media", "1")
            .build()
        val resolveHeaders = headersBuilder()
            .set("Referer", episodeUrl)
            .set("Accept", "application/json")
            .build()

        val resolved = document.select("#episode-servers li[data-watch]").parallelMap { server ->
            runCatching {
                val name = server.selectFirst(".watch-server-name")!!.text()
                val body = FormBody.Builder()
                    .add("ep", episodeId)
                    .add("kind", "watch")
                    .add("id", server.attr("data-watch"))
                    .build()
                val link = client.post(resolveUrl, resolveHeaders, body).parseAs<ServerLink>().play
                Hoster(hosterUrl = link, hosterName = name)
            }
        }
        val hosters = resolved.mapNotNull { it.getOrNull() }
            .filter { isSupported(it.hosterUrl) }
            .distinctBy { it.hosterUrl }
        // Nothing usable and a lookup failed: show that error, which the user can retry, not an empty list
        if (hosters.isEmpty()) resolved.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        return hosters
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        extractVideos(hoster.hosterUrl, hoster.hosterName)
    }

    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val gdriveplayerExtractor by lazy { GdrivePlayerExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val sharedExtractor by lazy { SharedExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidbomExtractor by lazy { VidBomExtractor(client) }
    private val vidyardExtractor by lazy { VidYardExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vnxPlayerExtractor by lazy { VnxPlayerExtractor(client, headers) }

    private fun isSupported(url: String) = SUPPORTED_HOSTS.any { it in url } ||
        VnxPlayerExtractor.handles(url) ||
        DOOD_REGEX.containsMatchIn(url) ||
        VIDBOM_REGEX.containsMatchIn(url) ||
        STREAMWISH_REGEX.containsMatchIn(url)

    private suspend fun extractVideos(url: String, name: String): List<Video> = when {
        VnxPlayerExtractor.handles(url) -> vnxPlayerExtractor.videosFromUrl(url, name)

        url.contains("drive.google") -> {
            val embedUrlG = "https://gdriveplayer.to/embed2.php?link=$url"
            gdriveplayerExtractor.videosFromUrl(embedUrlG, "GdrivePlayer", headers)
        }

        url.contains("vidyard") -> vidyardExtractor.videosFromUrl(url)

        url.contains("ok.ru") -> okruExtractor.videosFromUrl(url)

        url.contains("mp4upload") -> mp4uploadExtractor.videosFromUrl(url, headers)

        url.contains("uqload") -> uqloadExtractor.videosFromUrl(url)

        url.contains("voe") -> voeExtractor.videosFromUrl(url)

        url.contains("shared") -> listOfNotNull(sharedExtractor.videosFromUrl(url))

        DOOD_REGEX.containsMatchIn(url) -> doodExtractor.videosFromUrl(url, "Dood mirror")

        VIDBOM_REGEX.containsMatchIn(url) -> vidbomExtractor.videosFromUrl(url)

        STREAMWISH_REGEX.containsMatchIn(url) -> streamwishExtractor.videosFromUrl(url) { "Mirror: $it" }

        else -> emptyList()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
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
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(quality, true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    companion object {
        // "قائمة-الانمي"
        private const val ANIME_LIST_PATH = "%d9%82%d8%a7%d8%a6%d9%85%d8%a9-%d8%a7%d9%84%d8%a7%d9%86%d9%85%d9%8a"
        private const val ANIME_SELECTOR = "div.anime-grid div.anime-card-poster > div.hover"
        private const val NEXT_PAGE_SELECTOR = ".pagination a.next"
        private const val EPISODE_SELECTOR = "#episodesList div.ep_num > a"

        private val EPISODE_ID_REGEX = Regex("""episodeId\s*=\s*(\d+)""")
        private val SUPPORTED_HOSTS = listOf("drive.google", "vidyard", "ok.ru", "mp4upload", "uqload", "voe", "shared")
        private val VIDBOM_REGEX = Regex("(?:v[aie]d[bp][aoe]?m|myvii?d|segavid|v[aei]{1,2}dshar[er]?)\\.(?:com|net|org|xyz)(?::\\d+)?/(?:embed[/-])?([A-Za-z0-9]+)")
        private val DOOD_REGEX = Regex("((?:do*d(?:stream)?|playmogo)\\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream))/[de]/([0-9a-zA-Z]+)")
        private val STREAMWISH_REGEX = Regex("((?:streamwish|anime7u|animezd|ajmidyad|khadhnayad|yadmalik|hayaatieadhab)\\.(?:com|to|sbs))/(?:e/|v/|f/)?([0-9a-zA-Z]+)")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "dood")
        private val PREF_QUALITY_VALUES = PREF_QUALITY_ENTRIES
    }
}
