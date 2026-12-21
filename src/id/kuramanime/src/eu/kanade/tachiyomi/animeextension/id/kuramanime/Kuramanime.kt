package eu.kanade.tachiyomi.animeextension.id.kuramanime

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Kuramanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String) = AnimesPage(select(selector).map(::animeFromElement), selectFirst(nextPageSelector) != null)

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector())
    }

    private fun popularRequest(page: Int) = GET("$baseUrl/anime?page=$page")

    private fun popularAnimeSelector() = "div.filter__gallery > a"

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        thumbnail_url = element.selectFirst("div.set-bg")?.attr("data-setbg")
        title = element.selectFirst("div > h5")!!.text()
    }

    private fun popularAnimeNextPageSelector() = "div.product__pagination > a:last-child:not([aria-disabled='true'])"

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector())
    }

    private fun latestRequest(page: Int) = GET("$baseUrl/anime?order_by=updated&page=$page")

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector())
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList) = GET("$baseUrl/anime?search=$query&page=$page")

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
            val document = response.useAsJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesFromDocument(document) else episodes,
            )
        }
    }

    private fun detailsRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    private fun detailsParse(document: Document) = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.anime__details__pic")?.attr("data-setbg")

        val details = document.selectFirst("div.anime__details__text")!!

        title = details.selectFirst("div > h3")!!.text().replace("Judul: ", "")

        val infos = details.selectFirst("div.anime__details__widget")!!
        artist = infos.select("li:contains(Studio:) > a").eachText().joinToString().takeUnless(String::isEmpty)
        status = parseStatus(infos.selectFirst("li:contains(Status:) > a")?.text())

        genre = infos.select("li:contains(Genre:) > a, li:contains(Tema:) > a, li:contains(Demografis:) > a")
            .eachText()
            .joinToString { it.trimEnd(',', ' ') }
            .takeUnless(String::isEmpty)

        description = buildString {
            details.selectFirst("p#synopsisField")?.text()?.also(::append)

            details.selectFirst("div.anime__details__title > span")?.text()
                ?.also { append("\n\nAlternative names: $it\n") }

            infos.select("ul > li").eachText().forEach { append("\n$it") }
        }
    }

    private fun parseStatus(statusString: String?): Int = when (statusString) {
        "Sedang Tayang" -> SAnime.ONGOING
        "Selesai Tayang" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    private fun episodesFromDocument(document: Document): List<SEpisode> {
        val html = document.selectFirst(episodeListSelector())?.attr("data-content")
            ?: return emptyList()

        val newDoc = Jsoup.parse(html)

        val limits = newDoc.select("a.btn-secondary")

        return when {
            limits.isEmpty() -> { // 12 episodes or less
                newDoc.select("a")
                    .filterNot { it.attr("href").contains("batch") }
                    .map(::episodeFromElement)
                    .reversed()
            }

            else -> { // More than 12 episodes
                val (start, end) = limits.eachText().take(2).map {
                    it.filter(Char::isDigit).toInt()
                }

                val location = document.location()

                (end downTo start).map { episodeNumber ->
                    SEpisode.create().apply {
                        name = "Ep $episodeNumber"
                        episode_number = episodeNumber.toFloat()
                        setUrlWithoutDomain("$location/episode/$episodeNumber")
                    }
                }
            }
        }
    }

    private fun episodeListSelector() = "a#episodeLists"

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        name = element.text()
        episode_number = name.filter(Char::isDigit).toFloatOrNull() ?: 1F
    }

    // ============================ Video Links =============================
    // Shall we add "archive", "archive-v2"? archive.org usually returns a beautiful 403 xD
    private val supportedHosters = listOf("kuramadrive", "kuramadrive-v2", "filelions", "filemoon", "mega", "streamwish", "streamtape", "vidguard")

    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidguardExtractor by lazy { VidGuardExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val doc = response.useAsJsoup()

        val scriptData = doc.selectFirst("[data-kps]")?.attr("data-kps")
            ?.let(::getScriptData)
            ?: return emptyList()

        val csrfToken = doc.selectFirst("meta[name=csrf-token]")
            ?.attr("csrf-token")
            ?: return emptyList()

        val servers = doc.select("select#changeServer > option")
            .map { it.attr("value") to it.text().substringBefore(" (") }
            .filter { supportedHosters.contains(it.first) }

        val episodeUrl = response.request.url

        val headers = headersBuilder()
            .set("Referer", episodeUrl.toString())
            .set("X-Requested-With", "XMLHttpRequest")
            .build()

        return servers.parallelCatchingFlatMapBlocking { (server, serverName) ->
            val newHeaders = headers.newBuilder()
                .set("X-CSRF-TOKEN", csrfToken)
                .set("X-Fuck-ID", scriptData.tokenId)
                .set("X-Request-ID", getRandomString())
                .set("X-Request-Index", "0")
                .build()

            val hash = client.newCall(GET("$baseUrl/" + scriptData.authPath, newHeaders))
                .awaitSuccess()
                .bodyString()
                .trim('"')

            val newUrl = episodeUrl.newBuilder()
                .addQueryParameter(scriptData.tokenParam, hash)
                .addQueryParameter(scriptData.serverParam, server)
                .build()

            val playerDoc = client.newCall(GET(newUrl.toString(), headers))
                .awaitSuccess()
                .useAsJsoup()

            val url = playerDoc.selectFirst("div.video-content iframe")?.attr("src")
            when (server) {
                "filelions" if url != null -> streamWishExtractor.videosFromUrl(url)
                "filemoon" if url != null -> filemoonExtractor.videosFromUrl(url)

                // mega.nz source
                // server == "mega" && url != null -> streamtapeExtractor.videosFromUrl(url)
                "streamwish" if url != null -> streamWishExtractor.videosFromUrl(url)
                "streamtape" if url != null -> streamtapeExtractor.videosFromUrl(url)
                "vidguard" if url != null -> vidguardExtractor.videosFromUrl(url)
                else -> {
                    playerDoc.select("video#player > source").map {
                        val src = it.attr("src")
                        Video(videoUrl = src, videoTitle = "${it.attr("size")}p - $serverName")
                    }
                }
            }
        }
    }

    private fun getScriptData(scriptName: String): ScriptDataDto? {
        val assetsUrl = "$baseUrl/assets/js/$scriptName.js"

        return runCatching {
            val response = client.newCall(GET(assetsUrl, headers)).execute()
                .bodyString()

            // Extract the data from the window.process assignment
            val processEnvRegex = Regex("""window\.process\s*=\s*\{[\s\S]*?env:\s*\{([\s\S]*?)\}[\s\S]*?\}""")
            val envMatch = processEnvRegex.find(response) ?: return@runCatching null

            val envContent = envMatch.groupValues[1]

            // Parse each environment variable
            val envVars = mutableMapOf<String, String>()
            val varRegex = Regex("""(\w+):\s*['"]([^'"]+)['"]""")

            varRegex.findAll(envContent).forEach { match ->
                val key = match.groupValues[1]
                val value = match.groupValues[2]
                envVars[key] = value
            }

            ScriptDataDto(
                authPathPrefix = envVars["MIX_PREFIX_AUTH_ROUTE_PARAM"] ?: "",
                authPathSuffix = envVars["MIX_AUTH_ROUTE_PARAM"] ?: "",
                authKey = envVars["MIX_AUTH_KEY"] ?: "",
                authToken = envVars["MIX_AUTH_TOKEN"] ?: "",
                tokenParam = envVars["MIX_PAGE_TOKEN_KEY"] ?: "",
                serverParam = envVars["MIX_STREAM_SERVER_KEY"] ?: "",
            )
        }.onFailure {
            it.printStackTrace()
        }.getOrNull()
    }

    @Serializable
    internal data class ScriptDataDto(
        @SerialName("MIX_PREFIX_AUTH_ROUTE_PARAM")
        private val authPathPrefix: String,

        @SerialName("MIX_AUTH_ROUTE_PARAM")
        private val authPathSuffix: String,

        @SerialName("MIX_AUTH_KEY") private val authKey: String,
        @SerialName("MIX_AUTH_TOKEN") private val authToken: String,

        @SerialName("MIX_PAGE_TOKEN_KEY") val tokenParam: String,
        @SerialName("MIX_STREAM_SERVER_KEY") val serverParam: String,
    ) {
        val authPath = authPathPrefix + authPathSuffix
        val tokenId = "$authKey:$authToken"
    }

    private fun getRandomString(length: Int = 8): String {
        val allowedChars = ('a'..'z') + ('0'..'9')
        return (1..length)
            .map { allowedChars.random() }
            .joinToString("")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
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

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = PREF_QUALITY_ENTRIES
    }
}
