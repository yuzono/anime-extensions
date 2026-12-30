package eu.kanade.tachiyomi.animeextension.pt.donghuanosekai

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.pt.donghuanosekai.extractors.DonghuaNoSekaiExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class DonghuaNoSekai :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", baseUrl)
        .add("Origin", baseUrl)

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET(baseUrl, headers)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val animes = document.select(popularAnimeSelector()).map(::popularAnimeFromElement)
        val hasNext = popularAnimeNextPageSelector()?.let { document.selectFirst(it) != null } ?: false
        return AnimesPage(animes, hasNext)
    }

    private fun popularAnimeSelector() = "div.sidebarContent div.navItensTop li > a"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.attr("title")
        thumbnail_url = element.selectFirst("img")?.attr("src")
    }

    private fun popularAnimeNextPageSelector(): String? = null

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET("$baseUrl/lancamentos?pagina=$page", headers)

    private fun latestParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val animes = document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement)
        val hasNext = document.selectFirst(latestUpdatesNextPageSelector()) != null
        return AnimesPage(animes, hasNext)
    }

    private fun latestUpdatesSelector() = "div.boxContent div.itemE > a"

    private fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.selectFirst("div.title h3")!!.text()
        thumbnail_url = element.selectFirst("div.thumb img")?.attr("src")
    }

    private fun latestUpdatesNextPageSelector() = "ul.content-pagination > li.next"

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return searchAnimes(page, query, filters)
    }

    private suspend fun searchAnimes(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response.useAsJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    @Serializable
    data class SearchResponseDto(
        val results: List<String>,
        val page: Int,
        val total_page: Int = 1,
    )

    private val searchToken by lazy {
        client.newCall(GET("$baseUrl/donghuas", headers)).execute()
            .useAsJsoup()
            .selectFirst("div.menu_filter_box")!!
            .attr("data-secury")
    }

    override fun getFilterList() = DonghuaNoSekaiFilters.FILTER_LIST

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = DonghuaNoSekaiFilters.getSearchParameters(filters)
        val body = FormBody.Builder().apply {
            add("type", "lista")
            add("action", "getListFilter")
            add("limit", "30")
            add("token", searchToken)
            add("search", query.ifBlank { "0" })
            add("pagina", "$page")
            val filterData = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("filter_animation", params.animation)
                addQueryParameter("filter_audio", "undefined")
                addQueryParameter("filter_letter", params.letter)
                addQueryParameter("filter_order", params.orderBy)
                addQueryParameter("filter_status", params.status)
                addQueryParameter("type_url", "ONA")
            }.build().encodedQuery.orEmpty()

            val genres = params.genres.joinToString { "\"$it\"" }
            val delgenres = params.deleted_genres.joinToString { "\"$it\"" }

            add("filters", """{"filter_data": "$filterData", "filter_genre_add": [$genres], "filter_genre_del": [$delgenres]}""")
        }.build()

        return POST("$baseUrl/wp-admin/admin-ajax.php", body = body, headers = headers)
    }

    private fun searchParse(response: Response): AnimesPage = runCatching {
        val data = response.parseAs<SearchResponseDto>()
        val animes = data.results.map(Jsoup::parse)
            .mapNotNull { it.selectFirst(searchAnimeSelector()) }
            .map(::searchAnimeFromElement)
        val hasNext = data.total_page > data.page
        AnimesPage(animes, hasNext)
    }.getOrElse { AnimesPage(emptyList(), false) }

    private fun searchAnimeSelector() = "div.itemE > a"

    private fun searchAnimeFromElement(element: Element) = latestUpdatesFromElement(element)

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().useAsJsoup().let(::detailsParse).apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        },
    )

    private fun detailsRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun detailsParse(document: Document) = SAnime.create().apply {
        val doc = getRealDoc(document)
        setUrlWithoutDomain(doc.location())
        thumbnail_url = doc.selectFirst("div.poster > img")?.attr("src")
        val infos = doc.selectFirst("div.dados")!!

        title = infos.selectFirst("h1")!!.text()
        genre = infos.select("div.genresL > a").eachText().joinToString()
        artist = infos.selectFirst("ul > li:contains(Estúdio)")?.ownText()
        author = infos.selectFirst("ul > li:contains(Fansub)")?.ownText()
        status = infos.selectFirst("ul > li:contains(Status)")?.ownText().parseStatus()

        description = buildString {
            doc.select("div.articleContent:has(div:contains(Sinopse)) > div.context > p")
                .eachText()
                .joinToString("\n\n")
                .also(::append)

            append("\n")

            infos.select("ul.b_flex > li")
                .eachText()
                .forEach { append("\n$it") }
        }
    }

    // ============================== Episodes ==============================
    private fun episodeRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun episodesParse(response: Response): List<SEpisode> {
        val doc = getRealDoc(response.useAsJsoup())
        return doc.select(episodeListSelector()).map(::episodeFromElement)
    }

    private fun episodeListSelector() = "div.episode_list > div.item > a"

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        element.selectFirst("span.episode")!!.text().also {
            name = it
            episode_number = it.substringAfterLast(" ").toFloatOrNull() ?: 0F
        }
        date_upload = element.selectFirst("div.data")?.text().orEmpty().toDate()
    }

    // ============================ Video Links =============================
    private val extractor by lazy { DonghuaNoSekaiExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videoRequest(episode: SEpisode) = GET(baseUrl + episode.url, headers)

    private fun videosParse(response: Response): List<Video> {
        val doc = response.useAsJsoup()

        return doc.select("div.slideItem[data-video-url]").parallelCatchingFlatMapBlocking {
            client.newCall(GET(it.attr("data-video-url"), headers)).await()
                .useAsJsoup()
                .let(extractor::videosFromDocument)
        }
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
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================

    private fun getRealDoc(document: Document): Document = document.selectFirst("div.controles li.list-ep > a")?.let { link ->
        client.newCall(GET(link.attr("href")))
            .execute()
            .useAsJsoup()
    } ?: document

    private fun String?.parseStatus() = when (this?.run { trim().lowercase() }) {
        "completo" -> SAnime.COMPLETED
        "em lançamento" -> SAnime.ONGOING
        "em pausa" -> SAnime.ON_HIATUS
        else -> SAnime.UNKNOWN
    }

    private fun String.toDate(): Long = runCatching { DATE_FORMATTER.parse(trim())?.time }
        .getOrNull() ?: 0L

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("MMMM dd, yyyy", Locale("pt", "BR"))
        }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Qualidade preferida"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_VALUES = arrayOf("480p", "720p", "1080p")
    }
}
