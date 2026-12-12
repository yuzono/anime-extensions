package eu.kanade.tachiyomi.animeextension.all.supjav

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

@Source
abstract class SupJav :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    private val langPath = when (lang) {
        "en" -> ""
        else -> "/$lang"
    }

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl$langPath/popular/page/$page")
        .useAsJsoup()
        .toAnimesPage()

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select("div.posts > div.post > a").map(::animeFromElement)
        val hasNextPage = selectFirst("div.pagination li.active:not(:nth-last-child(2))") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))

        element.selectFirst("img")!!.run {
            title = attr("alt")
            thumbnail_url = absUrl("data-original").ifBlank { absUrl("src") }
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val link = query.toHttpUrlOrNull()
        if (link != null) {
            if (link.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val path = link.pathSegments.takeIf { it.isNotEmpty() }?.joinToString("/")
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$path", filters)
        }
        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return searchAnimeById(id)
        }
        val url = "$baseUrl$langPath/".toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            addQueryParameter("s", query)
        }.build()
        return client.get(url)
            .useAsJsoup()
            .toAnimesPage()
    }

    private suspend fun searchAnimeById(id: String): AnimesPage {
        val response = client.get("$baseUrl/$id")
        val details = animeDetailsParse(response.useAsJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchAnimeDetails(anime) else anime,
        episodes = if (fetchEpisodes) episodeList(anime) else episodes,
    )

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return animeDetailsParse(document).apply { url = anime.url }
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val content = document.selectFirst("div.content > div.post-meta")!!
        title = content.selectFirst("h2")!!.text()
        thumbnail_url = content.selectFirst("img")?.absUrl("src")

        content.selectFirst("div.cats")?.run {
            author = select("p:contains(Maker :) > a").textsOrNull()
            artist = select("p:contains(Cast :) > a").textsOrNull()
        }
        genre = content.select("div.tags > a").textsOrNull()
        status = SAnime.COMPLETED
    }

    private fun Elements.textsOrNull() = eachText().joinToString().takeUnless(String::isEmpty)

    // ============================== Episodes ==============================
    private fun episodeList(anime: SAnime): List<SEpisode> {
        val episode = SEpisode.create().apply {
            name = "JAV"
            episode_number = 1F
            url = anime.url
        }

        return listOf(episode)
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()

        val players = document.select("div.btnst > a").filter { it.text() in SUPPORTED_PLAYERS }
        val counts = players.groupingBy { it.text() }.eachCount()
        val seen = mutableMapOf<String, Int>()

        return players.map { element ->
            val player = element.text()
            val index = seen.getOrElse(player) { 0 } + 1
            seen[player] = index
            val playerName = SUPPORTED_PLAYERS.getValue(player)
            val id = element.attr("data-link").reversed()
            Hoster(
                hosterUrl = "$PROTECTOR_URL/supjav.php?c=$id",
                hosterName = if (counts.getValue(player) > 1) "$playerName $index" else playerName,
                internalData = player,
            )
        }
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    private val protectorHeaders by lazy {
        super.headersBuilder().set("referer", "$PROTECTOR_URL/").build()
    }

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = noRedirectClient.get(hoster.hosterUrl, protectorHeaders, ensureSuccess = false)
            .use { it.headers["location"] }
            ?.takeUnless(String::isEmpty)
            ?: return emptyList()

        return withContext(Dispatchers.IO) {
            when (hoster.internalData) {
                "ST" -> streamtapeExtractor.videosFromUrl(url)

                "VOE" -> voeExtractor.videosFromUrl(url)

                "FST" -> streamwishExtractor.videosFromUrl(url)

                "TV" -> {
                    val body = client.get(url, super.headersBuilder().build()).bodyString()
                    val playlistUrl = body.substringAfter("var urlPlay = '", "")
                        .substringBefore("';")
                        .takeUnless(String::isEmpty)
                        ?: return@withContext emptyList()

                    playlistUtils.extractFromHls(playlistUrl, url, videoNameGen = { "TV - $it" })
                        .distinctBy { it.videoUrl }
                }

                else -> emptyList()
            }
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private const val PROTECTOR_URL = "https://lk1.supremejav.com"

        private val SUPPORTED_PLAYERS = mapOf(
            "TV" to "TV",
            "FST" to "StreamWish",
            "VOE" to "Voe",
            "ST" to "Streamtape",
        )

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_TITLE = "Preferred video quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
