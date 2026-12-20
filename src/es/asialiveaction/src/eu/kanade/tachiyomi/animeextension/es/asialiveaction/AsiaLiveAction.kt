package eu.kanade.tachiyomi.animeextension.es.asialiveaction

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vkextractor.VkExtractor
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
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AsiaLiveAction :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vk"
        private val SERVER_LIST = arrayOf(
            "Filemoon",
            "StreamWish",
            "VidGuard",
            "Amazon",
            "AmazonES",
            "FileLions",
            "Vk",
            "Okru",
        )

        private val ALL_VIDEOS_REGEX = Regex("var\\s+allVideos\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage()
    }

    private fun popularRequest(page: Int): Request {
        val url = if (page == 1) {
            "$baseUrl/navegacion/"
        } else {
            "$baseUrl/navegacion/?pagina=$page"
        }
        return GET(url, headers)
    }

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select("ul.navegacion-grid li").map(::popularAnimeFromElement),
        selectFirst(popularAnimeNextPageSelector()) != null,
    )

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        val link = element.selectFirst("a")!!
        anime.setUrlWithoutDomain(link.attr("href"))
        anime.title = element.selectFirst("h5, h4, h3.Title, a.Title, span.Title")!!.text()
        val image = element.selectFirst("img")
        anime.thumbnail_url = image?.imageUrl()
        return anime
    }

    private fun popularAnimeNextPageSelector(): String = ".paginado a:has(i.fa-angle-right)"

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        return client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) {
                    document.select(episodeListSelector()).map(::episodeFromElement).reversed()
                } else {
                    episodes
                },
            )
        }
    }

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.Poster")?.attr("style")?.extractBackgroundUrl()
            ?: document.selectFirst("figure img")?.attr("abs:src")?.getHdImg()
        document.selectFirst("h2.Title, h1.Title")?.text()?.let { title = it }
        val descriptionText = document.select("section article > p")
            .joinToString("\n\n") { it.text() }
        description = descriptionText.takeIf { it.isNotBlank() }
        val genreText = document.select("footer a.tag").joinToString { it.text() }
        genre = genreText.takeIf { it.isNotBlank() }
        val artistText = document.select("#elenco .actor-nm").joinToString { it.text() }
        artist = artistText.takeIf { it.isNotBlank() }
        val statusText = document.selectFirst(".categorias .estado")?.text()?.lowercase()
        status = when {
            statusText?.contains("finalizado") == true -> SAnime.COMPLETED
            statusText?.contains("publicacion") == true -> SAnime.ONGOING
            statusText?.contains("publicación") == true -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private fun episodeListSelector() = "div.lista-episodios div.episodio-unico"

    private fun episodeFromElement(element: Element): SEpisode {
        val link = element.selectFirst("a") ?: throw Exception("Episode link not found")
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(link.attr("href"))
        val episodeLabel = element.selectFirst("b.numero-episodio")?.text().orEmpty()
        val epNum = getNumberFromEpsString(episodeLabel)
        episode.episode_number = epNum.toFloatOrNull() ?: 1f
        val title = element.selectFirst("span.episodio-serie")?.text()?.trim().orEmpty()
        episode.name = when {
            title.isNotBlank() && episodeLabel.isNotBlank() -> "$title - ${episodeLabel.trim()}"
            title.isNotBlank() -> title
            episodeLabel.isNotBlank() -> episodeLabel
            else -> link.attr("href").substringAfterLast('/').ifBlank { "Episodio" }
        }
        return episode
    }

    private fun getNumberFromEpsString(epsStr: String): String = epsStr.filter { it.isDigit() }

    private fun fetchUrls(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val linkRegex = "(http|ftp|https)://([\\w_-]+(?:\\.[\\w_-]+)+)([\\w.,@?^=%&:/~+#-]*[\\w@?^=%&/~+#-])".toRegex()
        return linkRegex.findAll(text)
            .map {
                it.value.trim()
                    .removeSurrounding("\"")
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")
            }
            .toList()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoRequest(episode: SEpisode): Request = GET(baseUrl + episode.url, headers)

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()

        val scriptData = document.selectFirst("script:containsData(var allVideos)")?.data()
        val allVideosUrls = scriptData?.let { data ->
            val allVideosJson = ALL_VIDEOS_REGEX.find(data)?.groupValues?.get(1)
                ?: return@let emptyList()

            buildList {
                val jsonObject = JSONObject(allVideosJson)
                jsonObject.keys().forEach { key ->
                    val videosArray = jsonObject.optJSONArray(key) ?: return@forEach
                    for (index in 0 until videosArray.length()) {
                        val videoEntry = videosArray.optJSONArray(index) ?: continue
                        val url = videoEntry.optString(1)
                        if (url.isNotBlank()) add(url)
                    }
                }
            }
        } ?: emptyList()

        val videoUrls = allVideosUrls.ifEmpty {
            document.select("script:containsData(var videos)")
                .flatMap { fetchUrls(it.data()) }
        }

        return videoUrls.distinct()
            .parallelCatchingFlatMapBlocking { serverVideoResolver(it) }
    }

    /*--------------------------------Video extractors------------------------------------*/
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }

    private suspend fun serverVideoResolver(url: String): List<Video> = when {
        arrayOf("vk").any(url) -> vkExtractor.videosFromUrl(url)

        arrayOf("ok.ru", "okru").any(url) -> okruExtractor.videosFromUrl(url)

        arrayOf("wishembed", "streamwish", "strwish", "wish").any(url) -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish:$it" })

        arrayOf("filemoon", "moonplayer").any(url) -> filemoonExtractor.videosFromUrl(url, prefix = "Filemoon:")

        arrayOf("vembed", "guard", "listeamed", "bembed", "vgfplay").any(url) -> vidGuardExtractor.videosFromUrl(url)

        arrayOf("filelions", "lion", "fviplions").any(url) -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "FileLions:$it" })

        !url.contains("disable") && (arrayOf("amazon", "amz").any(url)) -> {
            val body = client.newCall(GET(url)).awaitSuccess().useAsJsoup()
            return if (body.select("script:containsData(var shareId)").toString().isNotBlank()) {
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

        else -> emptyList()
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

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage()
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        return when {
            query.isNotBlank() -> {
                val urlBuilder = baseUrl.toHttpUrl().newBuilder()
                    .addQueryParameter("s", query)
                if (page > 1) urlBuilder.addQueryParameter("pagina", page.toString())
                GET(urlBuilder.build(), headers)
            }
            genreFilter.state != 0 -> {
                val urlBuilder = "$baseUrl/navegacion/".toHttpUrl().newBuilder()
                urlBuilder.addQueryParameter("genero[]", genreFilter.toUriPart())
                if (page > 1) urlBuilder.addQueryParameter("pagina", page.toString())
                GET(urlBuilder.build(), headers)
            }
            else -> popularRequest(page)
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Selecionar>", "all"),
                Pair("Acción", "accion"),
                Pair("Aventura", "aventura"),
                Pair("Ciencia Ficción", "ciencia-ficcion"),
                Pair("Comedia", "comedia"),
                Pair("Drama", "drama"),
                Pair("Deporte", "deporte"),
                Pair("Erótico", "erotico"),
                Pair("Escolar", "escolar"),
                Pair("Extraterrestres", "extraterrestres"),
                Pair("Fantasía", "fantasia"),
                Pair("Histórico", "historico"),
                Pair("Horror", "horror"),
                Pair("Lucha", "lucha"),
                Pair("Misterio", "misterio"),
                Pair("Música", "musica"),
                Pair("Psicológico", "psicologico"),
                Pair("Romance", "romance"),
                Pair("Sobrenatural", "sobrenatural"),
                Pair("Yaoi / BL", "yaoi-bl"),
                Pair("Yuri / GL", "yuri-gl"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun Array<String>.any(url: String): Boolean = this.any { url.contains(it, ignoreCase = true) }

    private fun String?.getHdImg(): String? {
        if (this.isNullOrEmpty() || !this.contains("tmdb")) return this

        val pattern = """(https://image\.tmdb\.org/t/p/)([\w_]+)(/\S*)""".toRegex()
        return pattern.replace(this) { matchResult ->
            "${matchResult.groupValues[1]}w500${matchResult.groupValues[3]}"
        }
    }

    private fun Element.imageUrl(): String? {
        val dataSrc = absUrl("data-src").takeIf { it.isNotBlank() }
        val src = absUrl("src").takeIf { it.isNotBlank() }
        val rawDataSrc = attr("data-src").takeIf { it.isNotBlank() }?.toAbsoluteUrl()
        val rawSrc = attr("src").takeIf { it.isNotBlank() }?.toAbsoluteUrl()
        return dataSrc ?: src ?: rawDataSrc ?: rawSrc
    }

    private fun String.extractBackgroundUrl(): String? {
        val match = """url\((['"]?)(.+?)\1\)""".toRegex().find(this) ?: return null
        return match.groupValues[2].toAbsoluteUrl()
    }

    private fun String.toAbsoluteUrl(): String = when {
        startsWith("http://") || startsWith("https://") -> this
        startsWith("//") -> "https:$this"
        startsWith("/") -> "$baseUrl$this"
        else -> "$baseUrl/$this"
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }
}
