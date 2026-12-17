package eu.kanade.tachiyomi.animeextension.de.animebase

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.de.animebase.extractors.UnpackerExtractor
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
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeBase :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/favorites").useAsJsoup()
        return AnimesPage(document.select(POPULAR_SELECTOR).map(::animeFromElement), false)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href").replace("/link/", "/anime/"))
        thumbnail_url = element.selectFirst("div.thumbnail img")?.absUrl("src")
        title = element.selectFirst("div.caption h3")!!.text()
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/updates").useAsJsoup()
        return AnimesPage(document.select("div.box-header + div.box-body > a").map(::animeFromElement), false)
    }

    // =============================== Search ===============================
    override fun getFilterList() = AnimeBaseFilters.FILTER_LIST

    // Fetched for every search: the token belongs to the session cookie, which expires
    private suspend fun getSearchToken(): String = client.get("$baseUrl/searching", cacheControl = CacheControl.FORCE_NETWORK)
        .useAsJsoup()
        .selectFirst("form > input[name=_token]")!!
        .attr("value")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val params = AnimeBaseFilters.getSearchParameters(filters)

        if (params.list.isEmpty()) {
            val token = getSearchToken()
            val body = FormBody.Builder()
                .add("_token", token)
                .add("name_serie", query)
                .add("jahr", params.year.toIntOrNull()?.toString() ?: "")
                .apply {
                    params.languages.forEach { add("dubsub[]", it) }
                    params.genres.forEach { add("genre[]", it) }
                }.build()
            val document = client.post("$baseUrl/searching", headers, body).useAsJsoup()
            val animes = document.select("div.col-lg-9.col-md-8 div.box-body > a").map(::animeFromElement)
            return AnimesPage(animes, false)
        }

        // pages like filmlist or animelist
        val document = client.get("$baseUrl/${params.list}${params.letter}?page=$page").useAsJsoup()
        val animes = document.select(POPULAR_SELECTOR).map(::animeFromElement)
        val hasNext = document.selectFirst("ul.pagination li > a[rel=next]") != null
        return AnimesPage(animes, hasNext)
    }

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
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val boxBody = document.selectFirst("div.box-body.box-profile > center")!!
        title = boxBody.selectFirst("h3")!!.text()
        thumbnail_url = boxBody.selectFirst("img")!!.absUrl("src")

        val infosDiv = document.selectFirst("div.box-body > div.col-md-9")!!
        status = parseStatus(infosDiv.getInfo("Status"))
        genre = infosDiv.select("strong:contains(Genre) + p > a").eachText()
            .joinToString()
            .takeIf(String::isNotBlank)

        description = buildString {
            infosDiv.getInfo("Beschreibung")?.also(::append)

            infosDiv.getInfo("Originalname")?.also { append("\nOriginal name: $it") }
            infosDiv.getInfo("Erscheinungsjahr")?.also { append("\nErscheinungsjahr: $it") }
        }
    }

    private fun parseStatus(status: String?) = when (status.orEmpty()) {
        "Laufend" -> SAnime.ONGOING
        "Abgeschlossen" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun Element.getInfo(selector: String) = selectFirst("strong:contains($selector) + p")?.text()

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document) = document.select("div.tab-content > div > div.panel")
        .mapNotNull(::episodeFromElement)
        .sortedWith(
            compareBy(
                { it.name.startsWith("Film ") },
                { it.name.startsWith("Special ") },
                { it.episode_number },
            ),
        ).reversed()

    private fun episodeFromElement(element: Element): SEpisode? {
        val selectorClass = element.classNames().firstOrNull { it.startsWith("episode-div") } ?: return null
        return SEpisode.create().apply {
            val epname = element.selectFirst("h3")?.text() ?: "Episode 1"
            val language = when (element.selectFirst("button")?.attr("data-dubbed").orEmpty()) {
                "0" -> "Subbed"
                else -> "Dubbed"
            }

            name = epname
            scanlator = language
            episode_number = epname.substringBefore(":").substringAfter(" ").toFloatOrNull() ?: 0F
            setUrlWithoutDomain(element.baseUri() + "?selector=div.panel.$selectorClass")
        }
    }

    // ============================ Video Links =============================
    private val hosterSettings by lazy {
        mapOf(
            "Streamwish" to "https://streamwish.to/e/",
            "Voe.SX" to "https://voe.sx/e/",
            "Lulustream" to "https://lulustream.com/e/",
            "VTube" to "https://vtbe.to/embed-",
            "VidGuard" to "https://vembed.net/e/",
        )
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = "$baseUrl${episode.url}"
        val selector = url.toHttpUrl().queryParameter("selector") ?: return emptyList()
        val document = client.get(url).useAsJsoup()

        val nameCounts = mutableMapOf<String, Int>()
        return document.select("$selector div.panel-body > button")
            .filter { it.text() in hosterSettings.keys }
            .map {
                val server = it.text()
                val language = when (it.attr("data-dubbed")) {
                    "0" -> "SUB"
                    else -> "DUB"
                }
                val name = "$language $server"
                val count = nameCounts.merge(name, 1, Int::plus)!!
                Hoster(
                    hosterUrl = hosterSettings[server]!! + it.attr("data-streamlink"),
                    hosterName = if (count > 1) "$name $count" else name,
                    internalData = server,
                )
            }
    }

    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val unpackerExtractor by lazy { UnpackerExtractor(client, headers) }
    private val vidguardExtractor by lazy { VidGuardExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val language = hoster.hosterName.substringBefore(" ")
        val url = hoster.hosterUrl
        val videos = withContext(Dispatchers.IO) {
            when (val server = hoster.internalData) {
                "Streamwish" -> streamWishExtractor.videosFromUrl(url)
                "Voe.SX" -> voeExtractor.videosFromUrl(url)
                "VTube", "Lulustream" -> unpackerExtractor.videosFromUrl(url, server)
                "VidGuard" -> vidguardExtractor.videosFromUrl(url)
                else -> emptyList()
            }
        }

        return videos.map { video ->
            Video(
                videoUrl = video.videoUrl,
                videoTitle = "$language ${video.videoTitle}",
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val lang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        return sortedByDescending { it.hosterName.startsWith(lang) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val lang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(quality) },
                { RESOLUTION_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = PREF_LANG_TITLE
            entries = PREF_LANG_ENTRIES
            entryValues = PREF_LANG_VALUES
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    companion object {
        private const val POPULAR_SELECTOR = "div.table-responsive > a"
        private val RESOLUTION_REGEX = Regex("""(\d+)p""")

        private const val PREF_LANG_KEY = "preferred_sub"
        private const val PREF_LANG_TITLE = "Standardmäßig Sub oder Dub?"
        private const val PREF_LANG_DEFAULT = "SUB"
        private val PREF_LANG_ENTRIES = arrayOf("Sub", "Dub")
        private val PREF_LANG_VALUES = arrayOf("SUB", "DUB")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
