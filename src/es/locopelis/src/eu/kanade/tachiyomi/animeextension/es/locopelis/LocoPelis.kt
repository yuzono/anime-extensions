package eu.kanade.tachiyomi.animeextension.es.locopelis

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat

@Source
abstract class LocoPelis :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "DoodStream"
        private val SERVER_LIST = arrayOf("Okru", "DoodStream", "StreamTape", "StreamHideVid")

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd")
        }
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/pelicula/peliculas-mas-vistas?page=$page")

    private fun popularAnimeSelector(): String = "ul.peliculas li.peli_bx"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        title = element.select("h2.titpeli").text()
        thumbnail_url = element.select("div.peli_img div.peli_img_img a img").attr("src")
        description = element.select("div.peli_img div.peli_txt p").text().removeSurrounding("\"")
        setUrlWithoutDomain(element.select("div.peli_img div.peli_img_img a").attr("href"))
    }

    private fun popularAnimeNextPageSelector(): String = "#cn div ul.nav li ~ li"

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, fromElement: (Element) -> SAnime) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int) = GET("$baseUrl/pelicula/ultimas-peliculas?page=$page")

    private fun latestUpdatesSelector() = popularAnimeSelector()

    private fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    private fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        return when {
            query.isNotBlank() -> GET("$baseUrl/buscar/?q=$query&page=$page")
            genreFilter.state != 0 && !genreFilter.toUriPart().contains("pelicula/") -> GET("$baseUrl/categoria/${genreFilter.toUriPart()}/?page=$page")
            genreFilter.state != 0 && genreFilter.toUriPart().contains("pelicula/") -> GET("$baseUrl/${genreFilter.toUriPart()}?page=$page")
            else -> popularRequest(page)
        }
    }

    private fun searchAnimeSelector() = popularAnimeSelector()

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Selecionar>", ""),
                Pair("Últ. agregadas", "pelicula/ultimas-peliculas"),
                Pair("Últ. descargas", "pelicula/ultimas-descargas"),
                Pair("Más votadas", "pelicula/peliculas-mas-votadas"),
                Pair("Más visitadas", "pelicula/peliculas-mas-vistas"),
                Pair("Accion", "accion"),
                Pair("Adolescente", "adolescente"),
                Pair("Animacion e Infantil", "animacion-e-infantil"),
                Pair("Anime", "anime"),
                Pair("Artes Marciales", "artes-marciales"),
                Pair("Asiaticas", "asiaticas"),
                Pair("Aventura", "aventura"),
                Pair("Bélico (Guerra)", "belico"),
                Pair("Ciencia Ficcion", "ciencia-ficcion"),
                Pair("Cine negro", "cine-negro"),
                Pair("Comedia", "comedia"),
                Pair("Deporte", "deporte"),
                Pair("Documentales", "documentales"),
                Pair("Drama", "drama"),
                Pair("Eroticas +18", "eroticas"),
                Pair("Fantasia", "fantasia"),
                Pair("Hindu", "hindu"),
                Pair("Intriga", "intriga"),
                Pair("Musical", "musical"),
                Pair("Religiosas", "religiosas"),
                Pair("Romance", "romance"),
                Pair("Suspenso", "suspenso"),
                Pair("Terror", "terror"),
                Pair("Vampiros", "vampiros"),
                Pair("Western", "western"),
                Pair("Zombies", "zombies"),
            ),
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
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedAnime = animeDetailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.intsd div.peli_img_int img")?.attr("abs:src")
        description = document.selectFirst("div.content span div.sinoptxt strong")?.text()?.removeSurrounding("\"")
        status = SAnime.COMPLETED
        document.select("div.content div.details ul.dtalist li").map { it.text().lowercase() }.map { textContent ->
            when {
                "titulo latino" in textContent -> title = textContent.replace("titulo latino:", "").trim()
                "genero" in textContent -> genre = textContent.replace("genero:", "").trim()
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return document.select(".tab_container .tab_content iframe").map {
            SEpisode.create().apply {
                setUrlWithoutDomain(response.request.url.toString())
                name = "PELÍCULA"
                episode_number = 1f
                document.select("div.content div.details ul.dtalist li").map {
                    if (it.text().contains("Publicado:")) {
                        date_upload = it.text().replace("Publicado:", "").trim().toDate()
                    }
                }
            }
        }
    }

    private fun String.toDate(): Long = runCatching { DATE_FORMATTER.parse(trim())?.time }.getOrNull() ?: 0L

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return document.select(".tab_container .tab_content iframe").parallelCatchingFlatMapBlocking { iframe ->
            with(iframe.attr("src")) {
                when {
                    contains("streamtape") || contains("stp") || contains("stape")
                    -> StreamTapeExtractor(client).videosFromUrl(this, quality = "StreamTape")

                    contains("doodstream") || contains("dood.") || contains("d000d") || contains("ds2play") || contains("doods.")
                    -> DoodExtractor(client).videosFromUrl(this, "DoodStream")

                    contains("ok.ru") || contains("okru") -> OkruExtractor(client).videosFromUrl(this)

                    contains("vidhide") || contains("streamhide") || contains("guccihide") || contains("streamvid")
                    -> VidHideExtractor(client, headers).videosFromUrl(this)

                    else -> emptyList()
                }
            }
        }
    }

    // ============================== Settings ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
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
}
