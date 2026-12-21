package eu.kanade.tachiyomi.multisrc.animestream

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.GenresFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.OrderFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.SeasonFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.StatusFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.StudioFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.SubFilter
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters.TypeFilter
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

abstract class AnimeStream :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    protected open val preferences by getPreferencesLazy()

    companion object {
        const val PREFIX_SEARCH = "path:"
    }

    protected open val prefQualityDefault = "720p"
    protected open val prefQualityKey = "preferred_quality"
    protected open val prefQualityTitle = when (lang) {
        "pt-BR" -> "Qualidade preferida"
        else -> "Preferred quality"
    }
    protected open val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p", "144p")
    protected open val prefQualityEntries: List<String>
        get() = prefQualityValues

    protected open val videoSortPrefKey: String
        get() = prefQualityKey
    protected open val videoSortPrefDefault: String
        get() = prefQualityDefault

    protected open val SharedPreferences.qualityPref: String
        get() = getString(prefQualityKey, prefQualityDefault) ?: prefQualityDefault
    protected open val SharedPreferences.videoSortPref: String
        get() = getString(videoSortPrefKey, videoSortPrefDefault) ?: videoSortPrefDefault

    protected open val dateFormatter by lazy {
        val locale = when (lang) {
            "pt-BR" -> Locale("pt", "BR")
            else -> Locale.ENGLISH
        }
        SimpleDateFormat("MMMM d, yyyy", locale)
    }

    protected open val animeListUrl = "$baseUrl/anime"

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        fetchFilterList()
        return client.newCall(popularRequest(page)).awaitSuccess().use { response ->
            response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
        }
    }

    protected open fun popularRequest(page: Int) = GET("$animeListUrl/?page=$page&order=popular")

    protected open fun popularAnimeSelector() = searchAnimeSelector()

    protected open fun popularAnimeFromElement(element: Element) = searchAnimeFromElement(element)

    protected open fun popularAnimeNextPageSelector(): String? = searchAnimeNextPageSelector()

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        fetchFilterList()
        return client.newCall(latestRequest(page)).awaitSuccess().use { response ->
            response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
        }
    }

    protected open fun latestRequest(page: Int) = GET("$animeListUrl/?page=$page&order=update")

    protected open fun latestUpdatesSelector() = searchAnimeSelector()

    protected open fun latestUpdatesFromElement(element: Element) = searchAnimeFromElement(element)

    protected open fun latestUpdatesNextPageSelector(): String? = searchAnimeNextPageSelector()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val path = url.pathSegments.takeIf { it.isNotEmpty() }?.joinToString("/")
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$path", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val path = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/$path"))
                .awaitSuccess()
                .use(::searchAnimeByPathParse)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
            response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
        }
    }

    protected open fun searchAnimeByPathParse(response: Response): AnimesPage {
        val details = animeDetailsParse(response.useAsJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    protected open fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = AnimeStreamFilters.getSearchParameters(filters)
        return if (query.isNotEmpty()) {
            GET("$baseUrl/page/$page/?s=$query")
        } else {
            val multiString = buildString {
                if (params.genres.isNotEmpty()) append(params.genres + "&")
                if (params.seasons.isNotEmpty()) append(params.seasons + "&")
                if (params.studios.isNotEmpty()) append(params.studios + "&")
            }

            GET("$animeListUrl/?page=$page&$multiString&status=${params.status}&type=${params.type}&sub=${params.sub}&order=${params.order}")
        }
    }

    protected open fun searchAnimeSelector() = "div.listupd article a.tip"

    protected open fun searchAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("abs:href"))
        title = element.selectFirst("div.tt, div.ttl")!!.ownText()
        thumbnail_url = element.selectFirst("img")?.getImageUrl()
    }

    protected open fun searchAnimeNextPageSelector(): String? = "div.pagination a.next, div.hpage > a.r"

    private fun Document.toAnimesPage(
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ): AnimesPage = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // ============================== Filters ===============================

    /**
     * Disable it if you don't want the filters to be automatically fetched.
     */
    protected open val fetchFilters = true

    protected open val filtersSelector = "span.sec1 > div.filter > ul"

    protected open suspend fun fetchFilterList() {
        if (fetchFilters && !AnimeStreamFilters.filterInitialized()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    AnimeStreamFilters.filterElements =
                        client.newCall(GET(animeListUrl)).awaitSuccess()
                            .useAsJsoup()
                            .select(filtersSelector)
                }
            }
        }
    }

    protected open val filtersHeader = when (lang) {
        "pt-BR" -> "NOTA: Filtros serão ignorados se usar a pesquisa por nome!"
        else -> "NOTE: Filters are going to be ignored if using search text!"
    }

    protected open val filtersMissingWarning: String = when (lang) {
        "pt-BR" -> "Aperte 'Redefinir' para tentar mostrar os filtros"
        else -> "Press 'Reset' to attempt to show the filters"
    }

    protected open val genresFilterText = when (lang) {
        "pt-BR" -> "Gêneros"
        else -> "Genres"
    }

    protected open val seasonsFilterText = when (lang) {
        "pt-BR" -> "Temporadas"
        else -> "Seasons"
    }

    protected open val studioFilterText = when (lang) {
        "pt-BR" -> "Estúdios"
        else -> "Studios"
    }

    protected open val statusFilterText = "Status"

    protected open val typeFilterText = when (lang) {
        "pt-BR" -> "Tipo"
        else -> "Type"
    }

    protected open val subFilterText = when (lang) {
        "pt-BR" -> "Legenda"
        else -> "Subtitle"
    }

    protected open val orderFilterText = when (lang) {
        "pt-BR" -> "Ordem"
        else -> "Order"
    }

    override fun getFilterList(): AnimeFilterList = if (fetchFilters && AnimeStreamFilters.filterInitialized() && AnimeStreamFilters.filterElements.isNotEmpty()) {
        AnimeFilterList(
            GenresFilter(genresFilterText),
            SeasonFilter(seasonsFilterText),
            StudioFilter(studioFilterText),
            AnimeFilter.Separator(),
            StatusFilter(statusFilterText),
            TypeFilter(typeFilterText),
            SubFilter(subFilterText),
            OrderFilter(orderFilterText),
        )
    } else if (fetchFilters) {
        AnimeFilterList(AnimeFilter.Header(filtersMissingWarning))
    } else {
        AnimeFilterList()
    }

    // =========================== Anime Details ============================
    protected open val animeDetailsSelector = "div.info-content, div.right ul.data"
    protected open val animeAltNameSelector = ".alter"
    protected open val animeTitleSelector = "h1.entry-title"
    protected open val animeThumbnailSelector = "div.thumb > img, div.limage > img"
    protected open val animeGenresSelector = "div.genxed > a, li:contains(Genre:) a"
    protected open val animeDescriptionSelector = ".entry-content[itemprop=description], .desc"
    protected open val animeAdditionalInfoSelector = "div.spe > span, li:has(b)"

    protected open val animeStatusText = "Status"
    protected open val animeAuthorText = "Fansub"
    protected open val animeArtistText = when (lang) {
        "pt-BR" -> "Estudio"
        else -> "Studio"
    }

    protected open val animeAltNamePrefix = when (lang) {
        "pt-BR" -> "Nome(s) alternativo(s): "
        else -> "Alternative name(s): "
    }

    protected open fun getAnimeDescription(document: Document) = document.select(animeDescriptionSelector).lastOrNull()?.text()

    protected open fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst(animeTitleSelector)!!.text()
        thumbnail_url = document.selectFirst(animeThumbnailSelector)?.getImageUrl()

        val infos = document.selectFirst(animeDetailsSelector)!!
        genre = infos.select(animeGenresSelector).eachText().joinToString()

        status = parseStatus(infos.getInfo(animeStatusText))
        artist = infos.getInfo(animeArtistText)
        author = infos.getInfo(animeAuthorText)

        description = buildString {
            getAnimeDescription(document)?.also {
                append("$it\n\n")
            }

            document.selectFirst(animeAltNameSelector)?.text()
                ?.takeIf(String::isNotBlank)
                ?.also { append("$animeAltNamePrefix$it\n") }

            infos.select(animeAdditionalInfoSelector).eachText().forEach {
                append("$it\n")
            }
        }
    }

    protected open fun detailsRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedAnime = animeDetailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================== Episodes ==============================
    protected open fun episodeRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    protected open fun episodesParse(response: Response): List<SEpisode> {
        val doc = response.useAsJsoup()
        return doc.select(episodeListSelector()).map(::episodeFromElement)
    }

    protected open fun episodeListSelector() = "div.eplister > ul > li > a"

    protected open val episodePrefix = when (lang) {
        "pt-BR" -> "Episódio"
        else -> "Episode"
    }

    @Suppress("unused_parameter")
    protected open fun getEpisodeName(element: Element, epNum: String) = "$episodePrefix $epNum"

    protected open fun getEpisodeNumber(epNum: String) = epNum.substringBefore(" ").toFloatOrNull() ?: 0F

    protected open fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        element.selectFirst(".epl-num")!!.text().let {
            name = getEpisodeName(element, it)
            episode_number = getEpisodeNumber(it)
        }
        element.selectFirst(".epl-sub")?.text()?.let { scanlator = it }
        date_upload = element.selectFirst(".epl-date")?.text().let { dateFormatter.tryParse(it) }
    }

    // ============================ Video Links =============================
    protected open fun videoListSelector() = "select.mirror > option[data-index], ul.mirror a[data-em]"

    protected open fun videoRequest(episode: SEpisode): Request = GET(baseUrl + episode.url, headers)

    protected open fun videoParse(response: Response): List<Video> {
        val items = response.useAsJsoup().select(videoListSelector())
        return items.parallelCatchingFlatMapBlocking { element ->
            val name = element.text()
            val url = getHosterUrl(element)
            getVideoList(url, name)
        }
    }

    protected open suspend fun hosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::parseHosterList)

    protected open fun parseHosterList(response: Response): List<Hoster> = videoParse(response).toHosterList()

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = hosterList(episode)

    protected open suspend fun getHosterUrl(element: Element): String {
        val encodedData = when (element.tagName()) {
            "option" -> element.attr("value")
            "a" -> element.attr("data-em")
            else -> throw Exception()
        }

        return getHosterUrl(encodedData)
    }

    protected open fun getEpisodeIframeSelector() = "iframe[src~=.]"

    // Taken from LuciferDonghua
    protected open suspend fun getHosterUrl(encodedData: String): String {
        val doc = if (encodedData.toHttpUrlOrNull() == null) {
            String(Base64.decode(encodedData, Base64.DEFAULT))
                .let(Jsoup::parse) // string -> document
        } else {
            client.newCall(GET(encodedData, headers)).awaitSuccess().useAsJsoup()
        }

        return doc.selectFirst(getEpisodeIframeSelector())?.safeUrl()
            ?: doc.selectFirst("meta[content~=.][itemprop=embedUrl]")!!.safeUrl("content")
    }

    private fun Element.safeUrl(attribute: String = "src"): String {
        val value = attr(attribute)
        return when {
            value.startsWith("http") -> value
            value.startsWith("//") -> "https:$value"
            else -> absUrl(attribute).ifEmpty { value }
        }
    }

    protected open suspend fun getVideoList(url: String, name: String): List<Video> {
        Log.i(name, "getVideoList -> URL => $url || Name => $name")
        return emptyList()
    }

    protected open fun videoFromElement(element: Element): Video = throw UnsupportedOperationException()

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = prefQualityKey,
            title = prefQualityTitle,
            entries = prefQualityEntries,
            entryValues = prefQualityValues,
            default = prefQualityDefault,
            summary = "%s",
        )
    }

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.videoSortPref
        return sortedWith(
            compareBy { it.videoTitle.contains(quality, true) },
        ).reversed()
    }

    protected open fun parseStatus(statusString: String?): Int = when (statusString?.trim()?.lowercase()) {
        "completed", "completo" -> SAnime.COMPLETED
        "ongoing", "lançamento" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    protected open fun Element.getInfo(text: String): String? = selectFirst("span:contains($text)")
        ?.run {
            selectFirst("a")?.text() ?: ownText()
        }

    /**
     * Tries to get the image url via various possible attributes.
     * Taken from Tachiyomi's Madara multisrc.
     */
    protected open fun Element.getImageUrl(): String? = when {
        hasAttr("data-src") -> attr("abs:data-src")
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
        else -> attr("abs:src")
    }.substringBefore("?resize")
}
