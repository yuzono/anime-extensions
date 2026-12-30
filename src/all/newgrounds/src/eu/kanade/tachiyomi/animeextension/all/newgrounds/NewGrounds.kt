package eu.kanade.tachiyomi.animeextension.all.newgrounds

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

private const val PAGE_SIZE = 20

@Source
abstract class NewGrounds :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val dateFormat = SimpleDateFormat("MMM dd, yyyy", Locale.ENGLISH)

    private val preferences by getPreferencesLazy()

    private val jsonHeaders = headers.newBuilder()
        .set("X-Requested-With", "XMLHttpRequest")
        .build()

    // requires desktop UA to return all video qualities
    private val videoListHeaders by lazy {
        headers.newBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36 OPR/140.0.0.0")
            .build()
    }

    private var csrfToken: String? = null

    private suspend fun getCsrfToken(): String {
        csrfToken?.let { return it }

        val document = client.get(baseUrl).asJsoup()

        return document
            .selectFirst("meta[name=csrf-token]")
            ?.attr("content")
            ?.also { csrfToken = it }
            ?: throw Exception("CSRF token not found")
    }

    private suspend fun getListing(page: Int, section: String, filters: AnimeFilterList = AnimeFilterList()): AnimesPage {
        if (section == PREF_SECTIONS["Your Feed"]) return getUserFeed(section)
        val offset = (page - 1) * PAGE_SIZE

        val url = "$baseUrl/$section".toHttpUrl().newBuilder()
            .addQueryParameter("inner", "1")
            .addQueryParameter("offset", offset.toString())

        if (filters.isNotEmpty()) {
            filters.firstInstanceOrNull<GenreFilter>().ifFilterSet {
                url.addQueryParameter("genre", GENRE.values.elementAt(it.state))
            }
            filters.firstInstanceOrNull<SortingFilter>().ifFilterSet {
                if (it.state?.index != 0) {
                    val sortOption = SORTING.values.elementAt(it.state?.index ?: return@ifFilterSet)
                    val direction = if (it.state?.ascending == true) "asc" else "desc"
                    url.addQueryParameter(
                        "sort",
                        "$sortOption-$direction",
                    )
                }
            }
        }

        val requestUrl = url.build()
        val html = client.get(requestUrl, jsonHeaders).parseAs<ResponseDto>().content
        val fragment = Jsoup.parseBodyFragment(html, requestUrl.toString())

        val selector = animeSelector(section)
        val anime = fragment.select(selector).map { animeFromElement(it, section) }
        val hasNextPage = fragment.selectFirst("#load-more-items a") != null

        return AnimesPage(anime, hasNextPage)
    }

    private suspend fun getUserFeed(section: String): AnimesPage {
        val response = client.get("$baseUrl/$section")
        val document = response.asJsoup()

        val selector = animeSelector(section)
        val anime = document.select(selector).map { animeFromElement(it, section) }

        return AnimesPage(anime, false)
    }

    // Latest

    private fun getLatestSection(): String = preferences.getString("LATEST", PREF_SECTIONS["Latest"])!!

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(page, getLatestSection())

    // Browse

    private fun getPopularSection(): String = preferences.getString("POPULAR", PREF_SECTIONS["Popular"])!!

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(page, getPopularSection())

    // Search

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // Handle deeplink
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host == baseUrl.toHttpUrl().host) {
            val segments = url.pathSegments
            if (segments.getOrNull(0) == "portal" && segments.getOrNull(1) == "view") {
                val anime = getAnimeDetails(
                    SAnime.create().apply {
                        setUrlWithoutDomain(url.toString())
                    },
                ).apply {
                    setUrlWithoutDomain(url.toString())
                    initialized = true
                }

                return AnimesPage(listOf(anime), false)
            }

            throw Exception("Unsupported url")
        }

        // Handle search

        // prepare and apply age rating
        val ageRatingGroup = filters.firstInstanceOrNull<AgeRatingGroup>()

        if (ageRatingGroup?.state?.any { it.state } == true) {
            val body = FormBody.Builder()
                .add("_token", getCsrfToken())
                .apply {
                    ageRatingGroup.state
                        .filter { it.state }
                        .forEach { checkbox ->
                            val rating = ageRatings.entries
                                .firstOrNull { it.value == checkbox.name }
                                ?.key ?: return@forEach

                            add("suitabilities[]", rating)
                        }
                }
                .build()

            client.post(
                url = "$baseUrl/suitabilities",
                body = body,
            ).use { }
        }

        val hasSearchFilters =
            filters.firstInstanceOrNull<AuthorFilter>()?.state?.isNotEmpty() == true ||
                filters.firstInstanceOrNull<TagsFilter>()?.state?.isNotEmpty() == true ||
                filters.firstInstanceOrNull<LengthFilterGroup>()?.state?.any { it.state.isNotEmpty() } == true ||
                filters.firstInstanceOrNull<DateFilterGroup>()?.state?.any { it.state.isNotEmpty() } == true ||
                filters.firstInstanceOrNull<FrontpagedFilter>()?.state == true

        return if (query.isNotEmpty() || hasSearchFilters) {
            searchWithFilters(page, query, filters)
        } else {
            getListing(page, getPopularSection(), filters)
        }
    }

    private suspend fun searchWithFilters(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val searchUrl = "$baseUrl/search/conduct/movies".toHttpUrl().newBuilder()
            .addQueryParameter("inner", "1")
            .addQueryParameter("page", page.toString())

        if (query.isNotEmpty()) searchUrl.addQueryParameter("terms", query)

        filters.firstInstanceOrNull<MatchAgainstFilter>().ifFilterSet {
            searchUrl.addQueryParameter("match", MATCH_AGAINST.values.elementAt(it.state))
        }
        filters.firstInstanceOrNull<TuningFilterGroup>()?.state?.let { group ->
            group.firstInstanceOrNull<TuningExactFilter>().ifFilterSet {
                searchUrl.addQueryParameter("exact", "1")
            }
            group.firstInstanceOrNull<TuningAnyFilter>().ifFilterSet {
                searchUrl.addQueryParameter("any", "1")
            }
        }
        filters.firstInstanceOrNull<AuthorFilter>().ifFilterSet {
            searchUrl.addQueryParameter("user", it.state)
        }
        filters.firstInstanceOrNull<GenreFilter>().ifFilterSet {
            searchUrl.addQueryParameter("genre", GENRE.values.elementAt(it.state))
        }
        filters.firstInstanceOrNull<LengthFilterGroup>()?.state?.let { group ->
            group.firstInstanceOrNull<MinLengthFilter>().ifFilterSet {
                searchUrl.addQueryParameter("min_length", it.state)
            }
            group.firstInstanceOrNull<MaxLengthFilter>().ifFilterSet {
                searchUrl.addQueryParameter("max_length", it.state)
            }
        }
        filters.firstInstanceOrNull<FrontpagedFilter>().ifFilterSet {
            searchUrl.addQueryParameter("frontpaged", "1")
        }
        filters.firstInstanceOrNull<DateFilterGroup>()?.state?.let { group ->
            group.firstInstanceOrNull<AfterDateFilter>().ifFilterSet {
                searchUrl.addQueryParameter("after", it.state)
            }
            group.firstInstanceOrNull<BeforeDateFilter>().ifFilterSet {
                searchUrl.addQueryParameter("before", it.state)
            }
        }
        filters.firstInstanceOrNull<SortingFilter>().ifFilterSet {
            if (it.state?.index != 0) {
                val sortOption = SORTING.values.elementAt(it.state?.index ?: return@ifFilterSet)
                val direction = if (it.state?.ascending == true) "asc" else "desc"
                searchUrl.addQueryParameter(
                    "sort",
                    "$sortOption-$direction",
                )
            }
        }
        filters.firstInstanceOrNull<TagsFilter>().ifFilterSet {
            searchUrl.addQueryParameter("tags", it.state)
        }

        val requestUrl = searchUrl.build()
        val html = client.get(requestUrl, jsonHeaders).parseAs<ResponseDto>().content
        val fragment = Jsoup.parseBodyFragment(html, requestUrl.toString())
        val anime = fragment.select("li:not(#results-load-more) a").map(
            ::animeFromListElement,
        )
        val hasNextPage = fragment.selectFirst("#results-load-more") != null

        return AnimesPage(anime, hasNextPage)
    }

    // Details

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get("$baseUrl${anime.url}").asJsoup()
        val relatedPlaylistUrl = document.selectFirst("div[id^=\"related_playlists\"] a:not([id^=\"related_playlists\"])")?.absUrl("href")
        val isPartOfSeries = relatedPlaylistUrl?.startsWith("$baseUrl/series") ?: false

        val newEpisodes = when {
            !fetchEpisodes -> episodes
            isPartOfSeries -> {
                val response2 = client.get(relatedPlaylistUrl, headers)
                val document2 = response2.asJsoup()
                parseEpisodeList(document2)
            }
            else -> listOf(
                SEpisode.create().apply {
                    episode_number = 1f
                    date_upload = dateFormat.tryParse(document.selectFirst("#sidestats  > dl:nth-of-type(2) > dd:first-of-type")?.text())
                    name = document.selectFirst("meta[name=\"title\"]")!!.attr("content")
                    setUrlWithoutDomain("$baseUrl${anime.url.replace("/view/","/video/")}")
                },
            )
        }

        return SAnimeUpdate(
            anime = if (fetchDetails) parseAnimeDetails(document) else anime,
            episodes = newEpisodes,
        )
    }

    private fun parseAnimeDetails(document: Document): SAnime {
        fun getStarRating(): String {
            val score: Double = document.selectFirst("#score_number")?.text()?.toDouble() ?: 0.0
            val fullStars = score.toInt()
            val hasHalfStar = (score % 1) >= 0.5
            val totalStars = if (hasHalfStar) fullStars + 1 else fullStars
            val emptyStars = 5 - totalStars

            return "✪".repeat(fullStars) + (if (hasHalfStar) "✪" else "") + "⬤".repeat(emptyStars) + " ($score)"
        }

        fun getAdultRating(): String {
            val rating = document.selectFirst("#embed_header h2")!!.className().substringAfter("rated-")
            return ageRatings[rating] ?: "❓"
        }

        fun getStats(): String {
            val statsElement = document.selectFirst("#sidestats > dl:first-of-type")
            val views = statsElement?.selectFirst("dd:first-of-type")?.text() ?: "?"
            val faves = statsElement?.selectFirst("dd:nth-of-type(2)")?.text() ?: "?"
            val votes = statsElement?.selectFirst("dd:nth-of-type(3)")?.text() ?: "?"

            return "👀 $views  |  ❤️ $faves  |  🗳️ $votes"
        }

        fun prepareDescription(): String {
            val descriptionElements = preferences.getStringSet("DESCRIPTION_ELEMENTS", setOf("short"))
                ?: return ""

            val shortDescription = document.selectFirst("meta[itemprop=\"description\"]")?.attr("content")
            val longDescription = document.selectFirst("#author_comments")?.wholeText()
            val statsSummary = "${getAdultRating()}  |  ${getStarRating()}  |  ${getStats()}"

            val description = StringBuilder()

            if (descriptionElements.contains("short")) {
                description.append(shortDescription)
            }

            if (descriptionElements.contains("long")) {
                longDescription?.trimStart()?.takeIf { it.isNotEmpty() }?.let {
                    description.append("\n\n").append(it)
                }
            }

            if (descriptionElements.contains("stats") || preferences.getBoolean("STATS_SUMMARY", false)) {
                description.append("\n\n" + statsSummary)
            }

            return description.toString()
        }

        val relatedPlaylistElement = document.selectFirst("div[id^=\"related_playlists\"] ")
        val relatedPlaylistUrl = relatedPlaylistElement?.selectFirst("a:not([id^=\"related_playlists\"])")?.absUrl("href")
        val relatedPlaylistName = relatedPlaylistElement?.selectFirst(".detail-title h4")?.text()
        val isPartOfSeries = relatedPlaylistUrl?.startsWith("$baseUrl/series") ?: false

        return SAnime.create().apply {
            title = relatedPlaylistName.takeIf { isPartOfSeries }
                ?: document.selectFirst("h2[itemprop=\"name\"]")!!.text()
            description = prepareDescription()
            author = document.selectFirst(".authorlinks > div:first-of-type .item-details-main")?.text()
            artist = document.select(".authorlinks > div:not(:first-of-type) .item-details-main").joinToString {
                it.text()
            }
            thumbnail_url = document.selectFirst("meta[itemprop=\"thumbnailUrl\"]")?.absUrl("content")
            genre = document.select(".tags li a").joinToString { it.text() } + document.selectFirst("div[id^=\"genre-view\"] dt")?.text()
            status = SAnime.ONGOING.takeIf { isPartOfSeries } ?: SAnime.COMPLETED
        }
    }

    private suspend fun parseEpisodeList(document: Document): List<SEpisode> {
        val ids = document.select("li.visual-link-container").map { it.attr("data-visual-link") }
        val formBody = FormBody.Builder()
            .add("ids", ids.toString())
            .add("component_params[include_author]", "1")
            .add("include_all_suitabilities", "1")
            .add("isAjaxRequest", "1")
            .build()

        val response = client.post("$baseUrl/visual-links-fetch", formBody)

        val simples = response.parseAs<VisualLinksResponseDto>().simples

        val episodes = simples.values
            .flatMap { it.values }
            .mapIndexed { index, ep ->
                SEpisode.create().apply {
                    episode_number = (index + 1).toFloat()
                    name = ep.title
                    scanlator = ep.user.userName
                    setUrlWithoutDomain("$baseUrl/portal/video/${ep.id}")
                }
            }

        return episodes.reversed()
    }

    // Video

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val response = client.get("$baseUrl${episode.url}", videoListHeaders)
        return videoListParse(response).toHosterList()
    }

    private fun videoListParse(response: Response): List<Video> {
        val dto = response.parseAs<VideoDto>()

        return dto.sources.flatMap { (quality, sources) ->
            sources.map { source ->
                Video(
                    videoTitle = quality,
                    videoUrl = source.src,
                    headers = headers,
                )
            }
        }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Common filters"),
        SortingFilter(),
        GenreFilter(),
        AnimeFilter.Header("Search filters"),
        MatchAgainstFilter(),
        TuningFilterGroup(),
        AuthorFilter(),
        TagsFilter(),
        LengthFilterGroup(),
        DateFilterGroup(),
        FrontpagedFilter(),
        AnimeFilter.Header("Persistent filters"),
        AgeRatingGroup(),
    )

    // ============================ Preferences =============================
    /*
        According to the labels on the website:
        Featured    -> /movies/featured
        Latest      -> /movies/browse
        Popular     -> /movies/popular
        Your Feed   -> /social/feeds/show/favorite-artists-movies
        Under Judgement -> /movies/browse?interval=all&artist-type=unjudged
     */

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = "POPULAR"
            title = "Popular section content"
            entries = PREF_SECTIONS.keys.toTypedArray()
            entryValues = PREF_SECTIONS.values.toTypedArray()
            setDefaultValue(PREF_SECTIONS["Popular"])
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                preferences.edit().putString(key, selected).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = "LATEST"
            title = "Latest section content"
            entries = PREF_SECTIONS.keys.toTypedArray()
            entryValues = PREF_SECTIONS.values.toTypedArray()
            setDefaultValue(PREF_SECTIONS["Latest"])
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                preferences.edit().putString(key, selected).commit()
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = "DESCRIPTION_ELEMENTS"
            title = "Description elements"
            entries = arrayOf("Short description", "Long description (author comments)", "Stats (score, favs, views)")
            entryValues = arrayOf("short", "long", "stats")
            setDefaultValue(setOf("short", "stats"))
            summary = "Elements to be included in description"

            setOnPreferenceChangeListener { _, newValue ->
                val selectedItems = newValue as Set<*>
                preferences.edit().putStringSet(key, selectedItems as Set<String>).apply()
                true
            }
        }.also(screen::addPreference)
    }

    // ========================== Helper Functions ==========================

    /**
     * Chooses an extraction technique for anime information, based on section selected in Preferences
     */
    private fun animeFromElement(element: Element, section: String): SAnime = if (section == PREF_SECTIONS["Your Feed"]) {
        animeFromFeedElement(element)
    } else {
        animeFromGridElement(element)
    }

    /**
     * Extracts anime information from element of grid-like list typical for /popular, /browse or /featured
     */
    private fun animeFromGridElement(element: Element): SAnime = SAnime.create().apply {
        title = element.selectFirst(".card-title h4")!!.text()
        author = element.selectFirst(".card-title span")?.text()?.replace("By ", "")
        description = element.selectFirst("a")?.attr("title")
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
        setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
    }

    /**
     * Extracts anime information from element of list returned in Your Feed
     */
    private fun animeFromFeedElement(element: Element): SAnime = SAnime.create().apply {
        title = element.selectFirst(".detail-title h4")!!.text()
        author = element.selectFirst(".detail-title strong")?.text()
        description = element.selectFirst(".detail-description")?.text()
        thumbnail_url = element.selectFirst(".item-icon img")?.absUrl("src")
        setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
    }

    /**
     * Extracts anime information from element of list typical for /search or /series
     */
    private fun animeFromListElement(element: Element): SAnime = SAnime.create().apply {
        title = element.selectFirst(".detail-title > h4")!!.text()
        author = element.selectFirst(".detail-title > span > strong")?.text()
        description = element.selectFirst(".detail-description")?.text()
        thumbnail_url = element.selectFirst(".item-icon img")?.absUrl("src")
        setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
    }

    /**
     * Returns CSS selector for anime, based on the section selected in Preferences
     */
    private fun animeSelector(section: String): String = if (section == PREF_SECTIONS["Your Feed"]) {
        "a.item-portalsubmission"
    } else {
        "a.inline-card-portalsubmission"
    }

    /**
     * Executes the given [action] if the filter is set to a meaningful value.
     *
     *  @param action A function to execute if the filter is set.
     */
    private inline fun <T> T?.ifFilterSet(action: (T) -> Unit) where T : AnimeFilter<*> {
        val state = this?.state
        if (this != null && state != null && state != "" && state != 0 && state != false) {
            action(this)
        }
    }

    companion object {
        private val PREF_SECTIONS = mapOf(
            "Featured" to "movies/featured",
            "Latest" to "movies/browse",
            "Popular" to "movies/popular",
            "Your Feed" to "social/feeds/show/favorite-artists-movies",
        )

        val ageRatings = mapOf(
            "e" to "🟩 Everyone",
            "t" to "🟦 Ages 13+",
            "m" to "🟪 Ages 17+",
            "a" to "🟥 Adults Only",
        )
    }
}
