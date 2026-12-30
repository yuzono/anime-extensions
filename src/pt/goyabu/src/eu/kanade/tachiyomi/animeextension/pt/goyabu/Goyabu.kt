package eu.kanade.tachiyomi.animeextension.pt.goyabu

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.bloggerextractor.BloggerExtractor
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

private val DATE_FORMATTER by lazy {
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ENGLISH)
}

@Source
abstract class Goyabu :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", baseUrl)
        .add("Origin", baseUrl)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET("$baseUrl?s=", headers)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val animes = document.select(popularAnimeSelector()).map(::popularAnimeFromElement)
        val hasNextPage = popularAnimeNextPageSelector()?.let { document.selectFirst(it) } != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun popularAnimeSelector() = "article.boxAN a"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.selectFirst("div.title")!!.text()
        thumbnail_url = element.selectFirst("img")?.attr("src")
    }

    private fun popularAnimeNextPageSelector(): String? = null

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val url = if (page == 1) {
            "$baseUrl/lancamentos"
        } else {
            "$baseUrl/lancamentos/page/$page"
        }
        return GET(url, headers)
    }

    private fun latestUpdatesSelector() = "article.boxEP a"

    private fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.selectFirst("div.title")!!.text()
        thumbnail_url = element.selectFirst("figure")?.attr("data-thumb")
    }

    private fun latestParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val animes = document.select(latestUpdatesSelector())
            .map(::latestUpdatesFromElement)

        val pagination = document.selectFirst("div.pagination")
        val hasNextPage = pagination?.let {
            val currentPage = it.attr("data-current-page").toIntOrNull() ?: 1
            val totalPages = it.attr("data-total-pages").toIntOrNull() ?: 1
            currentPage < totalPages
        } ?: false

        return AnimesPage(animes, hasNextPage)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host && url.host !in LEGACY_HOSTS) {
                throw Exception("Unsupported url")
            }
            val searchQuery = if (url.pathSegments.size > 1) {
                "${url.pathSegments[0]}/${url.pathSegments[1]}"
            } else {
                url.pathSegments.getOrNull(0)?.takeIf(String::isNotBlank)
                    ?: throw Exception("Unsupported url")
            }
            return getSearchAnime(page, "${PREFIX_SEARCH}$searchQuery", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val path = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/$path"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response.useAsJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .build()

        return GET(url, headers = headers)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val animes = document.select(searchAnimeSelector()).map(::searchAnimeFromElement)
        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun searchAnimeSelector() = popularAnimeSelector()

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector() = "div.pagination a:contains(›)"

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = getRealDoc(client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { it.asJsoup() })

        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    private fun detailsParse(document: Document): SAnime {
        val doc = document

        return SAnime.create().apply {
            setUrlWithoutDomain(doc.location())
            title = doc.selectFirst("div.streamer-info h1")!!.text()
            thumbnail_url = doc.selectFirst("div.streamer-poster img")?.attr("src")
            description = doc.selectFirst(".sinopse-full")?.text()
            genre = doc.select("div.filter-items a.filter-btn").eachText().joinToString(", ")
            status = when (doc.selectFirst(".streamer-info-list li.status")?.text()?.lowercase()) {
                "completo" -> SAnime.COMPLETED
                "lançamento" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(document: Document): List<SEpisode> {
        val script = document.selectFirst("script:containsData(const allEpisodes)")
            ?: return emptyList()

        val afterName = script.data()
            .substringAfter("const allEpisodes", missingDelimiterValue = "")
            .trimStart()
        if (!afterName.startsWith("=")) return emptyList()

        val jsonString = afterName.substringAfter("=")
            .substringBefore(";")
            .trim()
        if (jsonString.isEmpty()) return emptyList()

        val episodes = jsonString.parseAs<List<EpisodeDto>>(json)
        return episodes.reversed().map { it.toSEpisode() }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.useAsJsoup()

        return document.select("[data-blogger-url-encrypted]")
            .parallelCatchingFlatMapBlocking {
                val encrypted = it.attr("data-blogger-url-encrypted")
                val decoded = String(Base64.decode(encrypted, Base64.DEFAULT))
                val reversed = decoded.reversed()
                getVideosFromURL(reversed)
            }
    }

    private val bloggerExtractor by lazy { BloggerExtractor(client) }

    private suspend fun getVideosFromURL(url: String): List<Video> = when {
        "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers)
        else -> emptyList()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_VALUES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) },
                { REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // ============================= Utilities ==============================
    private fun getRealDoc(document: Document): Document {
        val menu = document.selectFirst(".episode-navigation span.lista")
        if (menu != null) {
            val originalUrl = menu.parent()!!.attr("href")
            val response = client.newCall(GET(originalUrl, headers)).execute()
            return response.useAsJsoup()
        }

        return document
    }

    companion object {
        const val PREFIX_SEARCH = "path:"

        // Old domains: keep in sync with their deeplink in build.gradle.kts
        private val LEGACY_HOSTS = setOf("goyabu.to")

        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Qualidade preferida"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_VALUES = arrayOf("360p", "720p", "1080p")
    }

    @Serializable
    data class EpisodeDto(
        val episodio: String,
        val link: String,
        @SerialName("episode_name")
        val episodeName: String,
        val audio: String?,
        val update: String,
    ) {
        fun toSEpisode(): SEpisode = SEpisode.create().apply {
            url = link
            name = "Episódio $episodio" + if (episodeName.isNotEmpty()) " - $episodeName" else ""
            episode_number = episodio.toFloatOrNull() ?: 1F
            date_upload = DATE_FORMATTER.tryParse(update.trim())
            scanlator = audio?.takeIf { it.isNotBlank() }?.let { "Áudio: $it" }
        }
    }
}
