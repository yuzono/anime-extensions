package eu.kanade.tachiyomi.multisrc.dooplay

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Multisrc class for the DooPlay wordpress theme.
 * This class takes some inspiration from Tachiyomi's Madara multisrc class.
 */
abstract class DooPlay :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder().add("Referer", baseUrl)

    protected open val preferences by getPreferencesLazy()

    companion object {
        /**
         * Useful for the URL intent handler.
         */
        const val PREFIX_SEARCH = "path:"
    }

    protected open val prefQualityDefault = "1080p"
    protected open val prefQualityKey = "preferred_quality"
    protected open val prefQualityTitle = when (lang) {
        "pt-BR" -> "Qualidade preferida"
        else -> "Preferred quality"
    }
    protected open val prefQualityValues = arrayOf("360p", "480p", "720p", "1080p")
    protected open val prefQualityEntries = prefQualityValues

    protected open val videoSortPrefKey = prefQualityKey
    protected open val videoSortPrefDefault = prefQualityDefault

    // ============================== Popular ===============================
    protected open fun popularAnimeUrl(page: Int): String = baseUrl

    protected open fun popularAnimeSelector() = "article.w_item_a > a"

    protected open fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val img = element.selectFirst("img")!!
        val url = element.selectFirst("a")?.attr("href") ?: element.attr("href")
        setUrlWithoutDomain(url)
        title = img.attr("alt")
        thumbnail_url = img.getImageUrl()
    }

    protected open fun popularAnimeNextPageSelector(): String? = null

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(popularAnimeUrl(page)).useAsJsoup()
        loadGenres()
        return popularAnimeParse(document)
    }

    protected open fun popularAnimeParse(document: Document): AnimesPage = AnimesPage(
        document.select(popularAnimeSelector()).map(::popularAnimeFromElement),
        popularAnimeNextPageSelector()?.let(document::selectFirst) != null,
    )

    // ============================== Episodes ==============================
    protected open fun episodeListSelector() = "ul.episodios > li"

    protected open val episodeNumberRegex by lazy { "(\\d+)$".toRegex() }
    protected open val seasonListSelector = "div#seasons > div"
    protected open val episodeDateSelector = ".date"

    protected open val episodeMovieText = when (lang) {
        "pt-BR" -> "Filme"
        else -> "Movie"
    }

    protected open val episodeSeasonPrefix = when (lang) {
        "pt-BR" -> "Temporada"
        else -> "Season"
    }

    /** Episodes of an anime details page, as returned by [getRealAnimeDoc]. */
    protected open fun episodeListParse(document: Document): List<SEpisode> {
        val seasonList = document.select(seasonListSelector)
        return if (seasonList.size < 1) {
            SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                episode_number = 1F
                name = episodeMovieText
            }.let(::listOf)
        } else {
            seasonList.flatMap(::getSeasonEpisodes).reversed()
        }
    }

    protected open fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.selectFirst("span.se-t")!!.text()
        return season.select(episodeListSelector()).mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }
    }

    protected open fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val epNum = element.selectFirst("div.numerando")!!.text()
            .trim()
            .let(episodeNumberRegex::find)
            ?.groupValues
            ?.last() ?: "0"
        val href = element.selectFirst("a[href]")!!
        val episodeName = href.ownText()
        episode_number = epNum.toFloatOrNull() ?: 0F
        date_upload = element.selectFirst(episodeDateSelector)
            ?.text()
            ?.toDate() ?: 0L
        name = "$episodeSeasonPrefix $seasonName x $epNum - $episodeName"
        setUrlWithoutDomain(href.attr("href"))
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = getRealAnimeDoc(client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup())

        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    // ============================ Video Links =============================

    /** The player options of an episode page, one [Hoster] each. */
    protected open val playerOptionSelector = "li.dooplay_player_option"

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        return hosterListParse(document)
    }

    /**
     * One hoster per [playerOptionSelector] element of the episode page. [fetchVideoList] hands the
     * element back to [playerVideoList], with the hoster's name and the page url.
     */
    protected open suspend fun hosterListParse(document: Document): List<Hoster> = document.select(playerOptionSelector).mapIndexed { index, player ->
        playerHoster(player, playerName(player).ifEmpty { "Player ${index + 1}" }, document.location())
    }

    /** A hoster named [name] whose [fetchVideoList] hands [player] back to [playerVideoList]. */
    protected fun playerHoster(player: Element, name: String, pageUrl: String) = Hoster(
        hosterName = name,
        internalData = PlayerData(player.outerHtml(), pageUrl).toJsonString(),
    )

    /** The hoster name of a player option, while it is still part of the episode page. */
    protected open fun playerName(player: Element): String = player.selectFirst("span.title")?.text().orEmpty()

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<PlayerData>()
        val player = Jsoup.parseBodyFragment(data.html, data.pageUrl).body().child(0)
        return playerVideoList(player, hoster.hosterName, data.pageUrl)
    }

    /** The videos of a player option found by [hosterListParse]. */
    protected open suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> = throw UnsupportedOperationException()

    @Serializable
    private class PlayerData(val html: String, val pageUrl: String)

    /** The embed url of a player option, from the theme's `doo_player_ajax` endpoint. */
    protected open suspend fun getPlayerUrl(player: Element): String? {
        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", player.attr("data-post"))
            .add("nume", player.attr("data-nume"))
            .add("type", player.attr("data-type"))
            .build()

        return client.post("$baseUrl/wp-admin/admin-ajax.php", body)
            .bodyString()
            .substringAfter("\"embed_url\":\"")
            .substringBefore("\",")
            .replace("\\", "")
            .takeIf(String::isNotBlank)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            if (url.pathSegments.size < 2) {
                throw Exception("Unsupported url")
            }
            val path = "${url.pathSegments[0]}/${url.pathSegments[1]}"
            return getSearchAnime(page, "${PREFIX_SEARCH}$path", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val path = query.removePrefix(PREFIX_SEARCH)
            val response = client.get("$baseUrl/$path", CacheControl.FORCE_NETWORK)
            val pageUrl = response.request.url.toString()
            val document = getRealAnimeDoc(response.useAsJsoup())
            val details = animeDetailsParse(document).apply {
                setUrlWithoutDomain(pageUrl)
                initialized = true
            }
            return AnimesPage(listOf(details), false)
        }

        val document = client.get(searchAnimeUrl(page, query, filters)).useAsJsoup()
        return searchAnimeParse(document)
    }

    protected open fun searchAnimeParse(document: Document): AnimesPage {
        val url = document.location()

        val animes = when {
            "/?s=" in url -> { // Search by name.
                document.select(searchAnimeSelector()).map { element ->
                    searchAnimeFromElement(element)
                }
            }

            else -> { // Search by some kind of filter, like genres or popularity.
                document.select(latestUpdatesSelector()).map { element ->
                    popularAnimeFromElement(element)
                }
            }
        }

        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    protected open fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String = when {
        query.isBlank() -> {
            filters
                .firstOrNull { it.state != 0 }
                ?.let {
                    val filter = it as UriPartFilter
                    buildString {
                        append("$baseUrl/${filter.toUriPart()}")
                        if (page > 1) append("/page/$page")
                    }
                } ?: popularAnimeUrl(page)
        }

        else -> baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("page/$page/")
            .addQueryParameter("s", query)
            .build()
            .toString()
    }

    protected open fun searchAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        val img = element.selectFirst("img")!!
        title = img.attr("alt")
        thumbnail_url = img.getImageUrl()
    }

    protected open fun searchAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    protected open fun searchAnimeSelector() = "div.result-item div.image a"

    // =========================== Anime Details ============================

    /**
     * Selector for the element on the anime details page that have some
     * additional info about the anime.
     *
     * @see [Element.getInfo]
     */
    protected open val additionalInfoSelector = "div#info"

    protected open val additionalInfoItems = when (lang) {
        "pt-BR" -> listOf("Título", "Ano", "Temporadas", "Episódios")
        else -> listOf("Original", "First", "Last", "Seasons", "Episodes")
    }

    protected open fun Document.getDescription(): String = selectFirst("$additionalInfoSelector p")
        ?.let { it.text() + "\n" }
        ?: ""

    /** Details of an anime details page, as returned by [getRealAnimeDoc]. */
    protected open fun animeDetailsParse(document: Document): SAnime {
        val sheader = document.selectFirst("div.sheader")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            sheader.selectFirst("div.poster > img")!!.let {
                thumbnail_url = it.getImageUrl()
                title = it.attr("alt").ifEmpty {
                    sheader.selectFirst("div.data > h1")!!.text()
                }
            }

            genre = sheader.select("div.data > div.sgeneros > a")
                .eachText()
                .joinToString()

            document.selectFirst(additionalInfoSelector)?.let { info ->
                description = buildString {
                    append(document.getDescription())
                    additionalInfoItems.forEach {
                        info.getInfo(it)?.let(::append)
                    }
                }
            }
        }
    }

    // =============================== Latest ===============================
    protected open fun latestUpdatesNextPageSelector() = "div.resppages > a > span.fa-chevron-right"

    protected open fun latestUpdatesSelector() = "div.content article > div.poster"

    protected open fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    protected open val latestUpdatesPath = when (lang) {
        "pt-BR" -> "episodio"
        else -> "episodes"
    }

    protected open fun latestUpdatesUrl(page: Int): String = "$baseUrl/$latestUpdatesPath/page/$page"

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(latestUpdatesUrl(page)).useAsJsoup()
        loadGenres()
        return latestUpdatesParse(document)
    }

    protected open fun latestUpdatesParse(document: Document): AnimesPage = AnimesPage(
        document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement),
        document.selectFirst(latestUpdatesNextPageSelector()) != null,
    )

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = prefQualityKey
            title = prefQualityTitle
            entries = prefQualityEntries
            entryValues = prefQualityValues
            setDefaultValue(prefQualityDefault)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }

        screen.addPreference(videoQualityPref)
    }

    // ============================== Filters ===============================

    /**
     * Disable it if you don't want the genres to be fetched.
     */
    protected open val fetchGenres = true

    /**
     * Automatically fetched genres from the source to be used in the filters.
     */
    protected open lateinit var genresArray: FilterItems

    override fun getFilterList(): AnimeFilterList = if (this::genresArray.isInitialized) {
        AnimeFilterList(
            AnimeFilter.Header(genreFilterHeader),
            FetchedGenresFilter(genresListMessage, genresArray),
        )
    } else if (fetchGenres) {
        AnimeFilterList(AnimeFilter.Header(genresMissingWarning))
    } else {
        AnimeFilterList()
    }

    private val genresMutex = Mutex()

    /** Runs [fetchGenresList] one call at a time, so concurrent listings fetch the genres once. */
    private suspend fun loadGenres() {
        if (!fetchGenres) return
        genresMutex.withLock {
            try {
                fetchGenresList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * Fetch the genres from the source to be used in the filters, unless they are already there.
     * Calls never overlap, and a failure only leaves the filters without genres.
     */
    protected open suspend fun fetchGenresList() {
        if (this::genresArray.isInitialized) return
        val items = client.get(genresListUrl()).useAsJsoup().let(::genresListParse)
        if (items.isNotEmpty()) {
            genresArray = items
        }
    }

    /**
     * The url of the page that have the genres list.
     */
    protected open fun genresListUrl(): String = baseUrl

    /**
     * Get the genres from the document.
     */
    protected open fun genresListParse(document: Document): FilterItems {
        val items = document.select(genresListSelector()).map {
            val name = it.text()
            val value = it.attr("href").substringAfter("$baseUrl/")
            Pair(name, value)
        }.toTypedArray()

        return if (items.isEmpty()) {
            items
        } else {
            arrayOf(Pair(selectFilterText, "")) + items
        }
    }

    protected open val selectFilterText = when (lang) {
        "pt-BR" -> "<Selecione>"
        else -> "<Select>"
    }

    protected open val genreFilterHeader = when (lang) {
        "pt-BR" -> "NOTA: Filtros serão ignorados se usar a pesquisa por nome!"
        else -> "NOTE: Filters are going to be ignored if using search text!"
    }

    protected open val genresMissingWarning: String = when (lang) {
        "pt-BR" -> "Aperte 'Redefinir' para tentar mostrar os gêneros"
        else -> "Press 'Reset' to attempt to show the genres"
    }

    protected open val genresListMessage = when (lang) {
        "pt-BR" -> "Gênero"
        else -> "Genre"
    }

    protected open fun genresListSelector() = "li:contains($genresListMessage) ul.sub-menu li > a"

    class FetchedGenresFilter(title: String, items: FilterItems) : UriPartFilter(title, items)

    open class UriPartFilter(
        displayName: String,
        private val vals: FilterItems,
    ) : AnimeFilter.Select<String>(
        displayName,
        vals.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart() = vals[state].second
    }

    // ============================= Utilities ==============================

    /**
     * The selector to the item in the menu (in episodes page) with the
     * anime page url.
     */
    protected open val animeMenuSelector = "div.pag_episodes div.item a[href] i.fa-bars"

    /**
     * If the document comes from a episode page, this function will get the
     * real/expected document from the anime details page. else, it will return the
     * original document.
     *
     * @return A document from a anime details page.
     */
    protected open suspend fun getRealAnimeDoc(document: Document): Document {
        val menu = document.selectFirst(animeMenuSelector)
        return if (menu != null) {
            val originalUrl = menu.parent()!!.attr("href")
            client.get(originalUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        } else {
            document
        }
    }

    /**
     * Tries to get additional info from an element at a anime details page,
     * like how many seasons it have, the year it was aired, etc.
     * Useful for anime description.
     */
    protected open fun Element.getInfo(substring: String): String? {
        val target = selectFirst("div.custom_fields:contains($substring)")
            ?: return null
        val key = target.selectFirst("b")!!.text()
        val value = target.selectFirst("span")!!.text()
        return "\n$key: $value"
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
    }

    /** Players named after a quality, as some sites label them, go first when it is the preferred one. */
    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!.lowercase()
        return sortedByDescending { it.hosterName.lowercase().contains(quality) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        return sortedWith(
            compareBy { it.videoTitle.lowercase().contains(quality.lowercase()) },
        ).reversed().preferFirst { it.videoTitle.lowercase().contains(quality.lowercase()) }
    }

    /**
     * Marks the first of a player's sorted videos preferred when it [matches] the user's preferences.
     * The app sorts each player's videos on their own and starts the first preferred video of any
     * player, so this is how a preference such as the server or quality reaches across players.
     */
    protected fun List<Video>.preferFirst(matches: (Video) -> Boolean): List<Video> = mapIndexed { index, video ->
        if (index == 0 && matches(video)) video.copy(preferred = true) else video
    }

    protected open val dateFormatter by lazy {
        SimpleDateFormat("MMMM. dd, yyyy", Locale.ENGLISH)
    }

    protected open fun String.toDate(): Long = runCatching { dateFormatter.parse(trim())?.time }
        .getOrNull() ?: 0L
}

typealias FilterItems = Array<Pair<String, String>>
