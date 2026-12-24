package eu.kanade.tachiyomi.multisrc.datalifeengine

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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

abstract class DataLifeEngine :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    protected abstract fun popularAnimeUrl(page: Int): String

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get(popularAnimeUrl(page))
        .use { parseAnimesPage(it.asJsoup()) }

    protected open fun popularAnimeSelector(): String = "div#dle-content > div.mov"

    protected open fun popularAnimeNextPageSelector(): String = "span.navigation > span:not(.nav_ext) + a"

    protected open fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.selectFirst("a[href]")!!.attr("href").toHttpUrl().encodedPath)
        thumbnail_url = element.selectFirst("img[src]")?.absUrl("src") ?: ""
        title = "${element.selectFirst("a[href]")!!.text()} ${element.selectFirst("span.block-sai")?.text() ?: ""}"
    }

    private fun parseAnimesPage(document: Document): AnimesPage = AnimesPage(
        document.select(popularAnimeSelector()).map(::popularAnimeFromElement),
        document.selectFirst(popularAnimeNextPageSelector()) != null,
    )

    // =============================== Search ===============================

    // TODO: Implement the *actual* search filters from : https://${baseUrl}/index.php?do=search
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.firstInstance<GenreFilter>()
        val subPageFilter = filterList.firstInstance<SubPageFilter>()

        val response = when {
            query.isNotBlank() -> {
                if (query.length < 4) throw Exception("La recherche est suspendue! La chaîne de recherche est vide ou contient moins de 4 caractères.")

                // The origin answers a POST from the app with 403 "Access denied"; the same search as a GET passes.
                val searchUrl = "$baseUrl/index.php".toHttpUrl().newBuilder()
                    .addQueryParameter("do", "search")
                    .addQueryParameter("subaction", "search")
                    .apply {
                        if (page > 1) {
                            addQueryParameter("search_start", page.toString())
                            addQueryParameter("full_search", "0")
                            addQueryParameter("result_from", "11")
                        }
                    }
                    .addQueryParameter("story", query)
                    .build()
                client.get(searchUrl)
            }

            genreFilter.state != 0 -> client.get("$baseUrl${genreFilter.toUriPart()}page/$page/")

            subPageFilter.state != 0 -> client.get("$baseUrl${subPageFilter.toUriPart()}page/$page/")

            else -> return getPopularAnime(page)
        }

        return response.use { parseAnimesPage(it.asJsoup()) }
    }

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

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}", CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, baseAnime: SAnime): SAnime = SAnime.create().apply {
        url = baseAnime.url
        title = baseAnime.title
        thumbnail_url = baseAnime.thumbnail_url
        description = (document.selectFirst("[itemprop=description]") ?: document.movInfo("Synopsis"))?.text()
        genre = document.movInfo("Genre")?.select("a")?.joinToString { it.text() }
    }

    /** The value next to the "[label]:" label of the info list. */
    private fun Document.movInfo(label: String): Element? = select("div.mov-label")
        .firstOrNull { it.text().startsWith(label, ignoreCase = true) }
        ?.nextElementSibling()

    // ============================== Episodes ==============================

    /**
     * Parses the episodes from the anime page. Each [SEpisode.url] is a comma-separated list of the
     * episode's embed urls, one per server.
     */
    protected abstract fun episodeListParse(document: Document): List<SEpisode>

    override fun getEpisodeUrl(episode: SEpisode): String = episode.url.substringBefore(",")

    // ============================ Video Links =============================

    /** An embed server: the keywords that identify its urls, and its extractor. */
    protected class Server(
        private vararg val keywords: String,
        val videosFromUrl: suspend (String) -> List<Video>,
    ) {
        fun matches(url: String) = keywords.any { url.contains(it) }
    }

    /** The supported servers, in matching order. Embeds of other servers are skipped. */
    protected abstract val servers: List<Server>

    private fun serverFor(url: String): Server? = servers.firstOrNull { it.matches(url) }

    /** The episode's embed urls. By default, [SEpisode.url] is the comma-separated list of them. */
    protected open suspend fun embedUrls(episode: SEpisode): List<String> = episode.url.split(",")

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = embedUrls(episode)
        .filter { it.isNotBlank() && serverFor(it) != null }
        .distinct()
        .map { Hoster(hosterUrl = it, hosterName = it.toHttpUrlOrNull()?.host ?: it) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = serverFor(hoster.hosterUrl)
        ?.videosFromUrl(hoster.hosterUrl)
        .orEmpty()

    // ============================= Utilities ==============================

    @JvmName("sortSEpisode")
    fun List<SEpisode>.sort(): List<SEpisode> = this.sortedWith(
        compareBy(
            { it.scanlator },
            { it.episode_number },
        ),
    ).reversed()

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString("preferred_server", "Upstream")!!
        val keywords = SERVER_KEYWORDS[server] ?: listOf(server)
        return sortedByDescending { hoster -> keywords.any { hoster.hosterUrl.contains(it, true) } }
    }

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
            entries = arrayOf("Upstream", "Vido", "StreamVid", "StreamHide", "Uqload", "Vudeo", "Doodstream", "Sibnet", "Okru", "VidMoly", "Vidara", "MixDrop", "Voe", "Lulustream")
            entryValues = arrayOf("Upstream", "Vido", "StreamVid", "StreamHide", "Uqload", "Vudeo", "dood", "sibnet", "okru", "vidmoly", "vidara", "mixdrop", "voe", "lulu")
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

    companion object {
        // Embed url keywords of each "preferred_server" value
        private val SERVER_KEYWORDS = mapOf(
            "StreamHide" to listOf("streamhide", "guccihide"),
            "dood" to listOf("dood", "d0000d", "vide0", "playmogo"),
            "okru" to listOf("ok.ru"),
            "mixdrop" to listOf("mixdrop", "miixdrop", "mxdrop"),
            "voe" to listOf("voe", "allisonargueworker"),
            "lulu" to listOf("lulu", "lplaygo", "luplaylu"),
        )
    }
}
