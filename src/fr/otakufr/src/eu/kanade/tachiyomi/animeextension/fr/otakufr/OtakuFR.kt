package eu.kanade.tachiyomi.animeextension.fr.otakufr

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.sendvidextractor.SendvidExtractor
import aniyomi.lib.sibnetextractor.SibnetExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.fr.otakufr.extractors.VidbmExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parallelMapNotNullBlocking
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class OtakuFR :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/en-cours".addPage(page), headers)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(POPULAR_SELECTOR, NEXT_PAGE_SELECTOR, ::popularAnimeFromElement)
    }

    private fun popularAnimeSelector(): String = POPULAR_SELECTOR

    private fun popularAnimeFromElement(element: Element): SAnime {
        val a = element.selectFirst("a.episode-name")!!

        return SAnime.create().apply {
            thumbnail_url = element.selectFirst("img")!!.attr("abs:src")
            setUrlWithoutDomain(a.attr("href"))
            title = a.text()
        }
    }

    private fun popularAnimeNextPageSelector(): String = NEXT_PAGE_SELECTOR

    // =============================== Latest ===============================

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.useAsJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        val subPageFilter = filterList.find { it is SubPageFilter } as SubPageFilter

        return when {
            query.isNotBlank() -> GET("$baseUrl/toute-la-liste-affiches/?q=$query".addPage(page), headers)
            genreFilter.state != 0 -> GET("$baseUrl${genreFilter.toUriPart()}".addPage(page), headers)
            subPageFilter.state != 0 -> GET("$baseUrl${subPageFilter.toUriPart()}".addPage(page), headers)
            else -> throw Exception("Either search something or select a filter")
        }
    }

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    private fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    // =========================== Anime Details ============================

    private fun Document.toAnimesPage(
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ): AnimesPage = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.useAsJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) document.select(EPISODE_LIST_SELECTOR).map(::episodeFromElement) else episodes,
            )
        }
    }

    private fun animeDetailsParse(document: Document): SAnime {
        val infoDiv = document.selectFirst("article.card div.episode")!!

        return SAnime.create().apply {
            status = infoDiv.selectFirst("li:contains(Statut)")?.let { parseStatus(it.ownText()) } ?: SAnime.UNKNOWN
            genre = infoDiv.select("li:contains(Genre:) ul li").joinToString(", ") { it.text() }
            author = infoDiv.selectFirst("li:contains(Studio d\\'animation)")?.ownText()
            description = buildString {
                append(infoDiv.select("> p:not(:has(strong)):not(:empty)").joinToString("\n\n") { it.text() })
                append("\n")
                infoDiv.selectFirst("li:contains(Autre Nom)")?.let { append("\n${it.text()}") }
                infoDiv.selectFirst("li:contains(Auteur)")?.let { append("\n${it.text()}") }
                infoDiv.selectFirst("li:contains(Réalisateur)")?.let { append("\n${it.text()}") }
                infoDiv.selectFirst("li:contains(Type)")?.let { append("\n${it.text()}") }
                infoDiv.selectFirst("li:contains(Sortie initiale)")?.let { append("\n${it.text()}") }
                infoDiv.selectFirst("li:contains(Durée)")?.let { append("\n${it.text()}") }
            }
        }
    }

    // ============================== Episodes ==============================

    private fun episodeFromElement(element: Element): SEpisode {
        val epText = element.ownText()

        return SEpisode.create().apply {
            setUrlWithoutDomain(element.attr("abs:href"))
            name = epText
            episode_number = Regex(" ([\\d.]+) (?:Vostfr|VF)").find(epText)
                ?.groupValues
                ?.get(1)
                ?.toFloatOrNull()
                ?: 1F
            date_upload = element.selectFirst("span")
                ?.text()
                .let(DATE_FORMATTER::tryParse)
        }
    }

    // ============================ Video Links =============================

    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidbmExtractor by lazy { VidbmExtractor(client, headers) }
    private val sendvidExtractor by lazy { SendvidExtractor(client, headers) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val sibnetExtractor by lazy { SibnetExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.useAsJsoup()

        val serversList = document.select("div.tab-content iframe[src]").parallelMapNotNullBlocking {
            val url = it.attr("abs:data-src")

            if (url.contains("parisanime.com")) {
                val docHeaders = headers.newBuilder().apply {
                    set("X-Requested-With", "XMLHttpRequest")
                }.build()
                val newDoc = runCatching {
                    client.newCall(
                        GET(url, headers = docHeaders),
                    ).awaitSuccess().useAsJsoup()
                }.getOrNull() ?: return@parallelMapNotNullBlocking null
                val resUrl = newDoc.selectFirst("div[data-url]")?.attr("data-url")
                    ?: return@parallelMapNotNullBlocking null
                if (resUrl.startsWith("//")) "https:$resUrl" else resUrl
            } else {
                url
            }
        }
        return serversList.parallelCatchingFlatMapBlocking(::getHosterVideos)
    }

    private suspend fun getHosterVideos(host: String): List<Video> = when {
        host.startsWith("https://doo") || host.contains("d0000d")
        -> doodExtractor.videosFromUrl(host, quality = "Doodstream")

        host.contains("streamwish") -> streamwishExtractor.videosFromUrl(host)

        host.contains("sibnet.ru") -> sibnetExtractor.videosFromUrl(host)

        host.contains("vadbam") -> vidbmExtractor.videosFromUrl(host)

        host.contains("sendvid.com") -> sendvidExtractor.videosFromUrl(host)

        host.contains("ok.ru") -> okruExtractor.videosFromUrl(host)

        host.contains("upstream") -> upstreamExtractor.videosFromUrl(host)

        host.startsWith("https://voe") -> voeExtractor.videosFromUrl(host)

        else -> emptyList()
    }

    // ============================= Utilities ==============================

    private fun String.addPage(page: Int): String = if (page == 1) {
        this
    } else {
        this.toHttpUrl().newBuilder().apply {
            addPathSegment("page")
            addPathSegment(page.toString())
        }.build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
                { it.videoTitle.contains(server, true) },
            ),
        ).reversed()
    }

    private fun parseStatus(statusString: String): Int = when (statusString) {
        "En cours" -> SAnime.ONGOING
        "Terminé" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    companion object {
        private const val POPULAR_SELECTOR = "div.list > article.card"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination > li.active ~ li"
        private const val EPISODE_LIST_SELECTOR = "div.list-episodes > a"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("d MMMM yyyy", Locale.FRENCH)
        }

        private val HOSTERS = arrayOf(
            "Streamwish",
            "Doodstream",
            "Sendvid",
            "Vidbm",
            "Okru",
            "Voe",
            "Sibnet",
            "Upstream",
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Streamwish"
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = HOSTERS
            entryValues = HOSTERS
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
        GenreFilter(),
        SubPageFilter(),
    )

    // copy($("div.dropdown-menu > a.dropdown-item").map((i,el) => `Pair("${$(el).text().trim()}", "${$(el).attr('href').trim().slice(18)}")`).get().join(',\n'))
    // on /
    private class GenreFilter :
        UriPartFilter(
            "Genres",
            arrayOf(
                Pair("<select>", ""),
                Pair("Action", "/genre/action/"),
                Pair("Aventure", "/genre/aventure/"),
                Pair("Comedie", "/genre/comedie/"),
                Pair("Crime", "/genre/crime/"),
                Pair("Démons", "/genre/demons/"),
                Pair("Drame", "/genre/drame/"),
                Pair("Ecchi", "/genre/ecchi/"),
                Pair("Espace", "/genre/espace/"),
                Pair("Fantastique", "/genre/fantastique/"),
                Pair("Gore", "/genre/gore/"),
                Pair("Harem", "/genre/harem/"),
                Pair("Historique", "/genre/historique/"),
                Pair("Horreur", "/genre/horreur/"),
                Pair("Isekai", "/genre/isekai/"),
                Pair("Jeux", "/genre/jeu/"),
                Pair("L'école", "/genre/lecole/"),
                Pair("Magical girls", "/genre/magical-girls/"),
                Pair("Magie", "/genre/magie/"),
                Pair("Martial Arts", "/genre/martial-arts/"),
                Pair("Mecha", "/genre/mecha/"),
                Pair("Militaire", "/genre/militaire/"),
                Pair("Musique", "/genre/musique/"),
                Pair("Mysterieux", "/genre/mysterieux/"),
                Pair("Parodie", "/genre/Parodie/"),
                Pair("Police", "/genre/police/"),
                Pair("Psychologique", "/genre/psychologique/"),
                Pair("Romance", "/genre/romance/"),
                Pair("Samurai", "/genre/samurai/"),
                Pair("Sci-Fi", "/genre/sci-fi/"),
                Pair("Seinen", "/genre/seinen/"),
                Pair("Shoujo", "/genre/shoujo/"),
                Pair("Shoujo Ai", "/genre/shoujo-ai/"),
                Pair("Shounen", "/genre/shounen/"),
                Pair("Shounen Ai", "/genre/shounen-ai/"),
                Pair("Sport", "/genre/sport/"),
                Pair("Super Power", "/genre/super-power/"),
                Pair("Surnaturel", "/genre/surnaturel/"),
                Pair("Suspense", "/genre/suspense/"),
                Pair("Thriller", "/genre/thriller/"),
                Pair("Tranche de vie", "/genre/tranche-de-vie/"),
                Pair("Vampire", "/genre/vampire/"),
            ),
        )

    private class SubPageFilter :
        UriPartFilter(
            "Sup-page",
            arrayOf(
                Pair("<select>", ""),
                Pair("Terminé", "/termine/"),
                Pair("Film", "/film/"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }
}
