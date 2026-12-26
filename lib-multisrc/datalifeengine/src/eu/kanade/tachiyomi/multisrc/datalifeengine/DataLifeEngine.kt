package eu.kanade.tachiyomi.multisrc.datalifeengine

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

abstract class DataLifeEngine :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    protected open fun popularAnimeSelector(): String = "div#dle-content > div.mov"

    protected open fun popularAnimeNextPageSelector(): String = "span.navigation > span:not(.nav_ext) + a"

    protected open fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.selectFirst("a[href]")!!.attr("href").toHttpUrl().encodedPath)
        thumbnail_url = element.selectFirst("img[src]")?.absUrl("src") ?: ""
        title = "${element.selectFirst("a[href]")!!.text()} ${element.selectFirst("span.block-sai")?.text() ?: ""}"
    }

    protected open fun popularRequest(page: Int): Request = GET(baseUrl)

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    protected open fun popularParse(response: Response): AnimesPage = response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)

    // =============================== Search ===============================

    // TODO: Implement the *actual* search filters from : https://${baseUrl}/index.php?do=search
    protected open fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        val subPageFilter = filterList.find { it is SubPageFilter } as SubPageFilter

        return when {
            query.isNotBlank() -> {
                if (query.length < 4) throw Exception("La recherche est suspendue! La chaîne de recherche est vide ou contient moins de 4 caractères.")

                val postHeaders = headers.newBuilder()
                    .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                    .add("Content-Type", "application/x-www-form-urlencoded")
                    .add("Host", baseUrl.toHttpUrl().host)
                    .add("Origin", baseUrl)
                    .add("Referer", "$baseUrl/")
                    .build()

                val cleanQuery = query.replace(" ", "+")
                if (page == 1) {
                    val postBody = "do=search&subaction=search&story=$cleanQuery".toRequestBody("application/x-www-form-urlencoded".toMediaType())
                    POST("$baseUrl/", body = postBody, headers = postHeaders)
                } else {
                    val postBody = "do=search&subaction=search&search_start=$page&full_search=0&result_from=11&story=$cleanQuery".toRequestBody("application/x-www-form-urlencoded".toMediaType())
                    POST("$baseUrl/index.php?do=search", body = postBody, headers = postHeaders)
                }
            }

            genreFilter.state != 0 -> {
                GET("$baseUrl${genreFilter.toUriPart()}page/$page/")
            }

            subPageFilter.state != 0 -> {
                GET("$baseUrl${subPageFilter.toUriPart()}page/$page/")
            }

            else -> popularRequest(page)
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    protected open fun searchParse(response: Response): AnimesPage = response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)

    protected open fun searchAnimeSelector(): String = popularAnimeSelector()

    protected open fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    protected open fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    private fun Document.toAnimesPage(
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ): AnimesPage = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // ============================== Filters ===============================

    abstract val categories: Array<Pair<String, String>>

    abstract val genres: Array<Pair<String, String>>

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La recherche de texte ignore les filtres"),
        SubPageFilter(categories),
        GenreFilter(genres),
    )

    private class SubPageFilter(categories: Array<Pair<String, String>>) :
        UriPartFilter(
            "Catégories",
            categories,
        )

    private class GenreFilter(genres: Array<Pair<String, String>>) :
        UriPartFilter(
            "Genres",
            genres,
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }
    // =========================== Anime Details ============================

    protected open fun detailsRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    protected open fun animeDetailsParse(document: Document): SAnime = throw UnsupportedOperationException()

    private fun animeDetailsParse(response: Response, baseAnime: SAnime): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = baseAnime.title
            thumbnail_url = baseAnime.thumbnail_url
            description = document.selectFirst("div.mov-desc span[itemprop=description]")?.text() ?: ""
            genre = document.select("div.mov-desc span[itemprop=genre] a").joinToString(", ") {
                it.text()
            }
        }
    }

    // ============================== Episodes ==============================

    protected open fun episodeRequest(anime: SAnime): Request = GET(baseUrl + anime.url, headers)

    protected open fun episodeListSelector(): String = throw UnsupportedOperationException()

    protected open fun episodeFromElement(element: Element): SEpisode = throw UnsupportedOperationException()

    protected open fun episodesParse(response: Response): List<SEpisode> = response.asJsoup().select(episodeListSelector()).map(::episodeFromElement)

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
                updatedAnime = animeDetailsParse(response, anime)
            }
        }
        if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================= Utilities ==============================

    @JvmName("sortSEpisode")
    fun List<SEpisode>.sort(): List<SEpisode> = this.sortedWith(
        compareBy(
            { it.scanlator },
            { it.episode_number },
        ),
    ).reversed()

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "720")!!
        val server = preferences.getString("preferred_server", "Upstream")!!

        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) },
                { it.videoTitle.contains(server, true) },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("720")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }

        val videoServerPref = ListPreference(screen.context).apply {
            key = "preferred_server"
            title = "Preferred server"
            entries = arrayOf("Upstream", "Vido", "StreamVid", "StreamHide", "Uqload", "Vudeo", "Doodstream", "Sibnet", "Okru")
            entryValues = arrayOf("Upstream", "Vido", "StreamVid", "StreamHide", "Uqload", "Vudeo", "dood", "sibnet", "okru")
            setDefaultValue("Upstream")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }

        screen.addPreference(videoQualityPref)
        screen.addPreference(videoServerPref)
    }
}
