package eu.kanade.tachiyomi.animeextension.es.cinecalidad

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.goodstramextractor.GoodStreamExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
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
import keiyoushi.utils.catchingFlatMapBlocking
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar

@Source
abstract class CineCalidad :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf(
            "YourUpload", "BurstCloud", "Voe", "Mp4Upload", "Doodstream",
            "Upload", "BurstCloud", "Upstream", "StreamTape", "Amazon",
            "Fastream", "Filemoon", "StreamWish", "Okru", "Streamlare",
        )

        private val REGEX_EPISODE_NAME = "^S(\\d+)-E(\\d+)$".toRegex()
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/page/$page")

    private fun popularAnimeSelector(): String = ".item[data-cf] .custom"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        title = element.select("img").attr("alt")
        thumbnail_url = element.select("img").attr("data-src")
        setUrlWithoutDomain(element.selectFirst("a")?.attr("href") ?: "")
    }

    private fun popularAnimeNextPageSelector(): String = ".nextpostslink"

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int): Request {
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        return GET("$baseUrl/fecha-de-lanzamiento/$currentYear/page/$page")
    }

    private fun latestUpdatesSelector(): String = popularAnimeSelector()

    private fun latestUpdatesFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    private fun latestUpdatesNextPageSelector(): String = popularAnimeNextPageSelector()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        val genreQuery = if (genreFilter.toUriPart().contains("fecha-de-lanzamiento")) {
            val currentYear = Calendar.getInstance().get(Calendar.YEAR)
            "$baseUrl/${genreFilter.toUriPart()}/$currentYear/page/$page"
        } else {
            "$baseUrl/${genreFilter.toUriPart()}/page/$page"
        }

        return when {
            query.isNotBlank() -> GET("$baseUrl/page/$page/?s=$query")
            genreFilter.state != 0 -> GET(genreQuery)
            else -> popularRequest(page)
        }
    }

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    private fun Document.toAnimesPage(selector: String, next: String?, from: (Element) -> SAnime) = AnimesPage(select(selector).map(from), next?.let { selectFirst(it) } != null)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Selecionar>", ""),
                Pair("Series", "ver-serie"),
                Pair("Estrenos", "fecha-de-lanzamiento/"),
                Pair("Destacadas", "#destacado"),
                Pair("Acción", "genero-de-la-pelicula/accion"),
                Pair("Animación", "genero-de-la-pelicula/animacion"),
                Pair("Anime", "genero-de-la-pelicula/anime"),
                Pair("Aventura", "genero-de-la-pelicula/aventura"),
                Pair("Bélico", "genero-de-la-pelicula/belica"),
                Pair("Ciencia ficción", "genero-de-la-pelicula/ciencia-ficcion"),
                Pair("Crimen", "genero-de-la-pelicula/crimen"),
                Pair("Comedia", "genero-de-la-pelicula/comedia"),
                Pair("Documental", "genero-de-la-pelicula/documental"),
                Pair("Drama", "genero-de-la-pelicula/drama"),
                Pair("Familiar", "genero-de-la-pelicula/familia"),
                Pair("Fantasía", "genero-de-la-pelicula/fantasia"),
                Pair("Historia", "genero-de-la-pelicula/historia"),
                Pair("Música", "genero-de-la-pelicula/musica"),
                Pair("Misterio", "genero-de-la-pelicula/misterio"),
                Pair("Terror", "genero-de-la-pelicula/terror"),
                Pair("Suspenso", "genero-de-la-pelicula/suspense"),
                Pair("Romance", "genero-de-la-pelicula/romance"),
                Pair("Dc Comics", "genero-de-la-pelicula/peliculas-de-dc-comics-online-cinecalidad"),
                Pair("Marvel", "genero-de-la-pelicula/universo-marvel"),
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
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesParse(document) else episodes,
            )
        }
    }

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        thumbnail_url = document.selectFirst(".single_left table img")?.attr("data-src")
        description = document.select(".single_left table p").text().removeSurrounding("\"").substringBefore("Títulos:")
        status = SAnime.UNKNOWN
        document.select(".single_left table p > span").map { it.text() }.forEach { textContent ->
            when {
                "Género" in textContent -> genre = textContent.replace("Género:", "").trim().split(", ").joinToString { it }
                "Creador" in textContent -> author = textContent.replace("Creador:", "").trim().split(", ").firstOrNull()
                "Elenco" in textContent -> artist = textContent.replace("Elenco:", "").trim().split(", ").firstOrNull()
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(document: Document): List<SEpisode> = if (document.location().contains("ver-pelicula")) {
        listOf(
            SEpisode.create().apply {
                name = "PELÍCULA"
                episode_number = 1f
                setUrlWithoutDomain(document.location())
            },
        )
    } else {
        document.select(".mark-1").mapIndexed { idx, it ->
            val epLink = it.select(".episodiotitle a").attr("href")
            val epName = it.select(".episodiotitle a").text()
            val nameSeasonEpisode = it.select(".numerando").text()
            val matchResult = REGEX_EPISODE_NAME.matchEntire(nameSeasonEpisode)

            val episodeName = if (matchResult != null) {
                val season = matchResult.groups[1]?.value
                val episode = matchResult.groups[2]?.value
                "T$season - E$episode - $epName"
            } else {
                "$nameSeasonEpisode $epName"
            }

            SEpisode.create().apply {
                name = episodeName
                episode_number = idx + 1f
                setUrlWithoutDomain(epLink)
            }
        }.reversed()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return document.select("#playeroptionsul li").catchingFlatMapBlocking {
            val link = it.attr("data-option")
            serverVideoResolver(link)
        }
    }

    private suspend fun serverVideoResolver(url: String): List<Video> {
        val embedUrl = url.lowercase()
        return when {
            embedUrl.contains("voe") -> VoeExtractor(client, headers).videosFromUrl(url)

            embedUrl.contains("ok.ru") || embedUrl.contains("okru") -> OkruExtractor(client).videosFromUrl(url)

            embedUrl.contains("filemoon") || embedUrl.contains("moonplayer") -> {
                val vidHeaders = headers.newBuilder()
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .add("Referer", "https://${url.toHttpUrl().host}/")
                    .build()
                FilemoonExtractor(client).videosFromUrl(url, prefix = "Filemoon:", headers = vidHeaders)
            }

            !embedUrl.contains("disable") && (embedUrl.contains("amazon") || embedUrl.contains("amz")) -> {
                val body = client.newCall(GET(url)).awaitSuccess().useAsJsoup()
                if (body.select("script:containsData(var shareId)").toString().isNotBlank()) {
                    val shareId = body.selectFirst("script:containsData(var shareId)")!!.data()
                        .substringAfter("shareId = \"").substringBefore("\"")
                    val amazonApiJson = client.newCall(GET("https://www.amazon.com/drive/v1/shares/$shareId?resourceVersion=V2&ContentType=JSON&asset=ALL"))
                        .awaitSuccess().useAsJsoup()
                    val epId = amazonApiJson.toString().substringAfter("\"id\":\"").substringBefore("\"")
                    val amazonApi =
                        client.newCall(GET("https://www.amazon.com/drive/v1/nodes/$epId/children?resourceVersion=V2&ContentType=JSON&limit=200&sort=%5B%22kind+DESC%22%2C+%22modifiedDate+DESC%22%5D&asset=ALL&tempLink=true&shareId=$shareId"))
                            .awaitSuccess().useAsJsoup()
                    val videoUrl = amazonApi.toString().substringAfter("\"FOLDER\":").substringAfter("tempLink\":\"").substringBefore("\"")
                    listOf(Video(videoUrl = videoUrl, videoTitle = "Amazon"))
                } else {
                    emptyList()
                }
            }

            embedUrl.contains("uqload") -> UqloadExtractor(client).videosFromUrl(url)

            embedUrl.contains("mp4upload") -> Mp4uploadExtractor(client).videosFromUrl(url, headers)

            embedUrl.contains("wishembed") || embedUrl.contains("streamwish") || embedUrl.contains("strwish") || embedUrl.contains("wish") || embedUrl.contains("wishfast") -> {
                val docHeaders = headers.newBuilder()
                    .add("Origin", "https://streamwish.to")
                    .add("Referer", "https://streamwish.to/")
                    .build()
                StreamWishExtractor(client, docHeaders).videosFromUrl(url, videoNameGen = { "StreamWish:$it" })
            }

            embedUrl.contains("doodstream") || embedUrl.contains("dood.") || embedUrl.contains("ds2play") || embedUrl.contains("doods.") -> {
                DoodExtractor(client).videosFromUrl(url.replace("https://doodstream.com/e/", "https://dood.to/e/"), "DoodStream")
            }

            embedUrl.contains("streamlare") -> StreamlareExtractor(client).videosFromUrl(url)

            embedUrl.contains("yourupload") || embedUrl.contains("upload") -> YourUploadExtractor(client).videoFromUrl(url, headers = headers)

            embedUrl.contains("burstcloud") || embedUrl.contains("burst") -> BurstCloudExtractor(client).videoFromUrl(url, headers = headers)

            embedUrl.contains("fastream") -> FastreamExtractor(client, headers).videosFromUrl(url, prefix = "Fastream:")

            embedUrl.contains("upstream") -> UpstreamExtractor(client).videosFromUrl(url)

            embedUrl.contains("streamtape") || embedUrl.contains("stp") || embedUrl.contains("stape") -> listOf(StreamTapeExtractor(client).videoFromUrl(url, quality = "StreamTape")!!)

            embedUrl.contains("ahvsh") || embedUrl.contains("streamhide") || embedUrl.contains("guccihide") || embedUrl.contains("streamvid") || embedUrl.contains("vidhide") -> VidHideExtractor(client, headers).videosFromUrl(url)

            embedUrl.contains("goodstream") -> GoodStreamExtractor(client, headers).videosFromUrl(url, name = "GoodStream: ")

            else -> UniversalExtractor(client).videosFromUrl(url, headers)
        }
    }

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
