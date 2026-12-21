package eu.kanade.tachiyomi.animeextension.es.ennovelas

import androidx.preference.ListPreference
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
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

@Source
abstract class EnNovelas :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularAnimeSelector(): String = ".block-post"

    private fun popularRequest(page: Int): Request = GET("$baseUrl/category/novelas-completas/page/$page")

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("a").attr("href"))
        anime.title = element.select("a .title").text()
        anime.thumbnail_url = element.select("a img").attr("data-img")
        anime.description = ""
        return anime
    }

    private fun popularAnimeNextPageSelector(): String = ".pagination .current ~ a"

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, fromElement: (Element) -> SAnime) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    // =============================== Latest ===============================

    private fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    private fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    private fun latestRequest(page: Int) = popularRequest(page)

    private fun latestUpdatesSelector() = popularAnimeSelector()

    // ============================== Episodes ==============================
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
                updatedAnime = detailsParse(response.asJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        val seasonIds = document.select(".listSeasons li[data-season]")
        var noEp = 1F
        if (seasonIds.any()) {
            seasonIds.reversed().forEach {
                try {
                    val headers = headers.newBuilder()
                        .add("authority", response.request.url.toString().substringAfter("https://").substringBefore("/wp-content"))
                        .add("referer", response.request.url.toString())
                        .add("accept", "*/*")
                        .add("accept-language", "es-MX,es;q=0.9,en;q=0.8")
                        .add("sec-ch-ua", "\"Google Chrome\";v=\"119\", \"Chromium\";v=\"119\", \"Not?A_Brand\";v=\"24\"")
                        .add("sec-ch-ua-mobile", "?0")
                        .add("sec-ch-ua-platform", "\"Windows\"")
                        .add("sec-fetch-dest", "empty")
                        .add("sec-fetch-mode", "cors")
                        .add("sec-fetch-site", "same-origin")
                        .add("user-agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36")
                        .add("x-requested-with", "XMLHttpRequest")
                        .build()
                    val season = getNumberFromEpsString(it.text())
                    val tmpClient = client.newBuilder()
                        .connectTimeout(30.seconds)
                        .writeTimeout(35.seconds)
                        .readTimeout(35.seconds)
                        .build()
                    tmpClient.newCall(GET("$baseUrl/wp-content/themes/vo2022/temp/ajax/seasons.php?seriesID=${it.attr("data-season")}", headers = headers))
                        .execute().useAsJsoup().select(".block-post").forEach { element ->
                            val ep = SEpisode.create()
                            val noEpisode = getNumberFromEpsString(element.selectFirst("a .episodeNum span:nth-child(2)")!!.text()).ifEmpty { noEp }
                            ep.setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
                            ep.name = "T$season - E$noEpisode - Cap" + element.selectFirst("a .title")!!.text().substringAfter("Cap")
                            ep.episode_number = noEp
                            episodeList.add(ep)
                            noEp += 1
                        }
                } catch (_: Exception) { }
            }
        } else {
            document.select(".block-post").forEach { element ->
                val ep = SEpisode.create()
                val noEpisode = getNumberFromEpsString(element.selectFirst("a .episodeNum span:nth-child(2)")!!.text())
                ep.setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
                ep.name = "Cap" + element.selectFirst("a .title")!!.text().substringAfter("Cap")
                ep.episode_number = noEpisode.toFloat()
                episodeList.add(ep)
            }
        }
        return episodeList.reversed()
    }

    private fun getNumberFromEpsString(epsStr: String): String = epsStr.filter { it.isDigit() }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val form = document.selectFirst("#btnServers form")
        val urlRequest = form?.attr("action") ?: ""
        val watch = form?.selectFirst("input")?.attr("value")
        val domainRegex = Regex("^(?:https?://)?(?:[^@/\\n]+@)?(?:www\\.)?([^:/?\\n]+)")
        val domainUrl = domainRegex.findAll(urlRequest).firstOrNull()?.value ?: ""

        val mediaType = "application/x-www-form-urlencoded".toMediaType()
        val body = "watch=$watch&submit=".toRequestBody(mediaType)
        val headers = headers.newBuilder()
            .add("authority", domainUrl.substringAfter("//"))
            .add("accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
            .add("accept-language", "es-MX,es;q=0.9,en;q=0.8")
            .add("content-type", "application/x-www-form-urlencoded")
            .add("origin", baseUrl)
            .add("referer", "$baseUrl/")
            .add("sec-ch-ua-mobile", "?0")
            .add("upgrade-insecure-requests", "1")
            .build()

        return client.newCall(POST(urlRequest, headers, body)).execute().useAsJsoup()
            .select(".serversList li")
            .parallelCatchingFlatMapBlocking { elm ->
                val frameString = elm.attr("abs:data-server")
                val link = frameString.substringAfter("src='").substringBefore("'")
                    .replace("https://api.mycdn.moe/sblink.php?id=", "https://streamsb.net/e/")
                    .replace("https://api.mycdn.moe/uqlink.php?id=", "https://uqload.is/embed-")

                when {
//                    link.contains("ok.ru") -> OkruExtractor(client).videosFromUrl(link)
//                    link.contains("vidmoly") -> VidmolyExtractor(client).getVideoList(link, "")
//                    link.contains("voe") -> VoeExtractor(client, headers).videosFromUrl(link)
//                    link.contains("vudeo") -> VudeoExtractor(client).videosFromUrl(link)
//                    link.contains("streamtape") -> listOfNotNull(StreamTapeExtractor(client).videoFromUrl(link))
//                    link.contains("uqload") -> {
//                        val htmlLink = if (link.contains(".html")) link else "$link.html"
//                        UqloadExtractor(client).videosFromUrl(htmlLink, "Uqload")
//                    }
//
//                    link.contains("dood") -> listOfNotNull(DoodExtractor(client).videoFromUrl(link))
//                    link.contains("streamlare") -> StreamlareExtractor(client).videosFromUrl(link)
//                    link.contains("dailymotion") -> DailymotionExtractor(client, headers).videosFromUrl(link)
                    else -> emptyList()
                }
            }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "Voex")
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle == quality) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // =============================== Search ===============================
    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = mutableListOf<SAnime>()
        val hasNextPage = document.select(".pagination .current ~ a").any()
        document.select(".block-post").forEach { element ->
            if (element.selectFirst("a")?.attr("href")?.contains("/series/") == true) {
                val anime = SAnime.create()
                anime.setUrlWithoutDomain(element.select("a").attr("href"))
                anime.title = element.select("a .title").text()
                anime.thumbnail_url = element.select("a img").attr("data-img")
                anime.description = ""
                animeList.add(anime)
            }
        }
        return AnimesPage(animeList, hasNextPage)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = if (query.startsWith(PREFIX_SEARCH)) {
        val id = query.removePrefix(PREFIX_SEARCH)
        client.newCall(GET("$baseUrl/search/$id", headers))
            .awaitSuccess()
            .use(::searchAnimeByIdParse)
    } else {
        client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response.asJsoup())
            .apply {
                setUrlWithoutDomain(response.request.url.toString())
                initialized = true
            }
        return AnimesPage(listOf(details), false)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        val yearFilter = filterList.find { it is YearFilter } as YearFilter
        val typeFilter = filterList.find { it is TypeFilter } as TypeFilter
        return when {
            query.isNotBlank() -> GET("$baseUrl/search/$query/page/$page/")
            genreFilter.state != 0 -> GET("$baseUrl/${genreFilter.toUriPart()}/page/$page/")
            yearFilter.state != 0 -> GET("$baseUrl/${yearFilter.toUriPart()}/page/$page/")
            typeFilter.state != 0 -> GET("$baseUrl/${typeFilter.toUriPart()}/page/$page/")
            else -> popularRequest(page)
        }
    }

    private fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    // =========================== Anime Details ============================
    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val title = document.selectFirst("[itemprop=\"name\"] a")?.text() ?: ""

        anime.title = title
        anime.description = document.selectFirst(".postDesc .post-entry div")?.text() ?: title
        anime.genre = document.select("ul.postlist li:nth-child(1) span a").joinToString { it.text() }
        anime.status = parseStatus(document.select("ul.postlist li:nth-child(8) .getMeta span a").text().trim())
        anime.artist = document.selectFirst(".postInfo > .getMeta > span:nth-child(2) > a")?.text() ?: ""
        anime.author = document.selectFirst("ul.postlist li:nth-child(3) span a")?.text() ?: ""
        return anime
    }

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("Continuous") -> SAnime.ONGOING
        statusString.contains("Finished") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
        GenreFilter(),
        YearFilter(),
        TypeFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Categorías",
            arrayOf(
                Pair("Seleccionar", ""),
                Pair("Novelas Mexicanas", "genre/novelas-mexicanas"),
                Pair("Novelas Colombianas", "genre/novelas-colombianas"),
                Pair("Series Y Novelas Turcas", "genre/series-y-novelas-turcas"),
                Pair("Novelas Brasileñas", "genre/novelas-brasilenas"),
                Pair("Novelas Americanas", "genre/novelas-americanas"),
                Pair("Novelas Españolas", "genre/novelas-espanolas"),
                Pair("Novelas Chilenas", "genre/telenovelas-chilenas"),
                Pair("Novelas Peruanas", "genre/novelas-peruanas"),
                Pair("Novelas Venezolanas", "genre/novelas-venezolanas"),
                Pair("Novelas Reino Unido", "genre/novelas-reino-unido"),
                Pair("Novelas Argentinas", "genre/novelas-argentinas"),
                Pair("Novelas Filipinas", "genre/novelas-filipinas"),
                Pair("Novelas Indias", "genre/novelas-indias"),
            ),
        )

    private class YearFilter :
        UriPartFilter(
            "Años",
            arrayOf(
                Pair("Seleccionar", ""),
                Pair("2024", "years/2024"),
                Pair("2023", "years/2023"),
                Pair("2022", "years/2022"),
                Pair("2021", "years/2021"),
                Pair("2020", "years/2020"),
                Pair("2019", "years/2019"),
                Pair("2018", "years/2018"),
                Pair("2017", "years/2017"),
                Pair("2016", "years/2016"),
                Pair("2015", "years/2015"),
            ),
        )
    private class TypeFilter :
        UriPartFilter(
            "Tipo",
            arrayOf(
                Pair("Seleccionar", ""),
                Pair("Peliculas", "movies"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val qualities = arrayOf(
            "Okru:1080p", "Okru:720p", "Okru:480p", "Okru:360p", "Okru:240p", "Okru:144p", // Okru
            "Fembed:1080p", "Fembed:720p", "Fembed:480p", "Fembed:360p", "Fembed:240p", "Fembed:144p", // Fembed
            "StreamSB:1080p", "StreamSB:720p", "StreamSB:480p", "StreamSB:360p", "StreamSB:240p", "StreamSB:144p", // StreamSB
            "Streamlare:1080p", "Streamlare:720p", "Streamlare:480p", "Streamlare:360p", "Streamlare:240p", // Streamlare
            "StreamTape", "Voex", "DoodStream", "YourUpload", "MixDrop", "Vidmoly", "Uqload",
        )
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = qualities
            entryValues = qualities
            setDefaultValue("Voex")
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
}
