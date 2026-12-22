package eu.kanade.tachiyomi.animeextension.es.jkanime

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.es.jkanime.extractors.JkanimeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.delegate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Jkanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val noRedirectClient = network.client.newBuilder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (response.isRedirect) {
                val location = response.header("Location")
                    ?: return@addInterceptor response

                val originalParams = request.url.queryParameterNames
                    .associateWith { request.url.queryParameter(it) }

                val redirectUrl = location.toHttpUrl().newBuilder().apply {
                    originalParams.forEach { (key, value) ->
                        if (value != null) addQueryParameter(key, value)
                    }
                }.build()

                val newRequest = request.newBuilder()
                    .url(redirectUrl)
                    .build()

                response.close()

                return@addInterceptor chain.proceed(newRequest)
            }
            response
        }.build()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        if (request.url.pathSegments.first() == "buscar") {
            return@addInterceptor noRedirectClient.newCall(request).execute()
        }
        chain.proceed(request)
    }

    private val preferences by getPreferencesLazy {
        clearOldPrefs()
    }

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    companion object {
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[JAP]"
        private val LANGUAGE_LIST = listOf("[JAP]", "[LAT]")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = listOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private val SERVER_LIST = Server.entries.map { it.label }
        private val PREF_SERVER_DEFAULT = SERVER_LIST.first()

        private const val PREF_EPISODES_INFO = "pref_episodes_info"
        private val EPISODES_INFO = mapOf(
            "Población rápida" to "0",
            "Solicitar información de la fuente" to "1",
        )

        private const val EAGER_HOSTERS = 3
        private val QUALITY_REGEX = Regex("""(\d+)p""")
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request = GET("$baseUrl/directorio?filtro=popularidad&p=$page", headers)

    private fun popularParse(response: Response) = searchParse(response)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request = if (page == 1) {
        GET(baseUrl, headers)
    } else {
        GET("$baseUrl/directorio?p=${page - 1}", headers)
    }

    private fun homepageAnimesSelector(): String = "div.trending_div div.custom_thumb_home a"

    private fun homepageAnimesFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.select("a").attr("abs:href").trim('/'))
        title = element.select("img").attr("alt")
        thumbnail_url = element.select("img").attr("abs:src")
    }

    private fun latestParse(response: Response): AnimesPage {
        val location = response.request.url.encodedPath
        return when {
            location.startsWith("/directorio") -> searchParse(response)

            else -> {
                val document = response.asJsoup()
                val animes = document.select(homepageAnimesSelector()).map(::homepageAnimesFromElement)
                AnimesPage(animes, true)
            }
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val dayFilter = filterList.firstInstance<DayFilter>()
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            when {
                dayFilter.state != 0 -> {
                    addPathSegment("horario")
                    addPathSegment("")
                    fragment(dayFilter.toValue())
                }

                query.isNotBlank() -> {
                    addPathSegment("buscar")
                    addPathSegment(query.replace(" ", "_"))
                }

                else -> {
                    addPathSegment("directorio")
                    addQueryParameter("p", page.toString())
                    filterList.filterIsInstance<UriPartFilterInterface>()
                        .mapNotNull { it.toQueryParam() }
                        .forEach { (name, value) -> addQueryParameter(name, value) }
                }
            }
        }

        return GET(url.build(), headers)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val location = document.location().toHttpUrl().encodedPath
        return when {
            location.startsWith("/directorio") -> searchAnimeParseDirectory(document)
            location.startsWith("/buscar") -> searchAnimeParseSearch(document)
            location.startsWith("/horario") -> searchAnimeParseSchedule(document)
            else -> AnimesPage(emptyList(), false)
        }
    }

    private fun searchAnimeParseDirectory(document: Document): AnimesPage {
        val animePageJson = document.selectFirst("script:containsData(var animes = )")?.data()
            ?.let { script -> pattern.find(script)?.groups[1]?.value }
            ?.takeIf { it.isNotBlank() }
            ?.let { jsonStr -> json.decodeFromString<AnimePageDto>(jsonStr) }
            ?: return AnimesPage(emptyList(), false)

        val animeList = animePageJson.data.map { animeDto ->
            SAnime.create().apply {
                setUrlWithoutDomain(animeDto.url)
                title = animeDto.title
                description = animeDto.synopsis
                thumbnail_url = animeDto.thumbnailUrl
                author = animeDto.studios
                status = animeDto.status?.let(::parseStatus) ?: SAnime.UNKNOWN
            }
        }
        return AnimesPage(animeList, !animePageJson.nextPageUrl.isNullOrBlank())
    }

    // Try to capture a JSON object assigned to `var animes = {...};` using a DOTALL regex.
    // Use non-greedy matching to get until the first closing brace followed by a semicolon.
    // Exclude possible closing braces followed by semicolons inside strings quoted by " or '.
    val pattern by lazy {
        Regex(
            """var\s+animes\s*=\s*(\{(?:[^"']|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')*?\})\s*;""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }

    private fun searchAnimeParseSearch(document: Document): AnimesPage {
        val animes = document.select("div.row div.row.page_directorio div.anime__item")
            .mapNotNull { element ->
                val itemText = element.selectFirst("div.anime__item__text a") ?: return@mapNotNull null
                SAnime.create().apply {
                    title = itemText.text()
                    thumbnail_url = element.selectFirst("div.g-0")?.attr("abs:data-setbg")
                    setUrlWithoutDomain(itemText.attr("href"))
                }
            }
        return AnimesPage(animes, false)
    }

    private fun searchAnimeParseSchedule(document: Document): AnimesPage {
        val day = document.location().substringAfterLast("#")
        val animeBox = document.selectFirst("h2:contains($day) ~ div.cajas")

        val animeList = animeBox?.select("div.boxx")?.mapNotNull { elm ->
            SAnime.create().apply {
                val url = elm.selectFirst("a")?.attr("abs:href")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                setUrlWithoutDomain(url)
                title = elm.selectFirst("img")?.attr("title") ?: return@mapNotNull null
                thumbnail_url = elm.selectFirst("img")?.attr("abs:src")
            }
        } ?: emptyList()

        return AnimesPage(animeList, false)
    }

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        document.selectFirst("div.anime__details__content div.anime_pic img")?.attr("abs:src")?.let { anime.thumbnail_url = it }
        document.selectFirst("div.anime__details__content div.anime_info h3")?.text()?.let { anime.title = it }
        document.selectFirst("div.anime__details__content div.anime_info p.scroll")?.text()?.let { anime.description = it }
        document.select("div.anime__details__content div.anime_data.pc li").forEach { animeData ->
            val data = animeData.select("span").text()
            if (data.contains("Generos:")) {
                anime.genre = animeData.select("a").joinToString { it.text() }
            }
            if (data.contains("Estado")) {
                anime.status = parseStatus(animeData.select("div").text())
            }
            if (data.contains("Studios")) {
                anime.author = animeData.select("a").text()
            }
        }

        return anime
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        // Fresh, as the episode list needs the page's CSRF token for the current session
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(document, anime) else episodes,
        )
    }

    private suspend fun fetchEpisodes(document: Document, anime: SAnime): List<SEpisode> {
        val token = document.selectFirst("meta[name=csrf-token]")!!.attr("content")
        val animeId = document.selectFirst("#guardar-anime[data-anime]")!!.attr("data-anime")
        val body = FormBody.Builder().add("_token", token).build()
        val episodeHeaders = headersBuilder()
            .set("Referer", getAnimeUrl(anime))
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val animePath = "/" + anime.url.trim('/')

        suspend fun episodesPage(page: Int) = client.post("$baseUrl/ajax/episodes/$animeId/$page", episodeHeaders, body)
            .parseAs<EpisodesPageDto>()

        // SimpleDateFormat isn't thread-safe, and updates can fetch several anime at once
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        val firstPage = episodesPage(1)
        val episodes = firstPage.data.mapTo(mutableListOf()) { it.toSEpisode(animePath, dateFormat) }

        if (preferences.episodeInfoPref == "0") {
            // The rest are numbered on from the first page, without their dates
            val lastNumber = firstPage.data.maxOfOrNull { it.number } ?: return emptyList()
            (1..firstPage.total - firstPage.data.size).mapTo(episodes) {
                EpisodeDto(lastNumber + it).toSEpisode(animePath, dateFormat)
            }
        } else {
            for (page in 2..firstPage.lastPage) {
                if (page % 10 == 0) delay(1.seconds)
                episodesPage(page).data.mapTo(episodes) { it.toSEpisode(animePath, dateFormat) }
            }
        }
        return episodes.sortedByDescending { it.episode_number }
    }

    private val languages = arrayOf(
        Pair(1, "[JAP]"),
        Pair(3, "[LAT]"),
        Pair(4, "[CHIN]"),
    )

    private fun Int?.getLang() = languages.firstOrNull { it.first == this }?.second ?: ""

    private suspend fun getVideoLinks(document: Document): List<Triple<String, String, String>> {
        val scriptServers = document.selectFirst("script:containsData(var video = [];)")?.data() ?: return emptyList()
        val isRemote = scriptServers.contains("= remote+'", true)
        val jsServer = scriptServers.substringAfter("var remote = '").substringBefore("'")
        val jsPath = scriptServers.substringAfter("= remote+'").substringBefore("'")

        val jsLinks = if (isRemote && jsServer.isNotEmpty()) {
            client.get(jsServer + jsPath).bodyString()
        } else {
            val regex = Regex("""var servers\s*=\s*(\[.*]);""", RegexOption.UNIX_LINES)
            regex.find(scriptServers)?.groupValues?.get(1)
        }?.parseAs<List<JsLinks>>().orEmpty().mapNotNull {
            val url = it.remote?.decodeBase64()?.utf8()?.trim() ?: return@mapNotNull null
            Triple(url, it.lang.getLang(), it.server.orEmpty())
        }

        val htmlLinks = document.select("div.bg-servers a").map {
            val serverId = it.attr("data-id")
            val lang = it.attr("class").substringAfter("lg_").substringBefore(" ").toIntOrNull()?.getLang() ?: ""
            val name = it.text()
            val url = scriptServers
                .substringAfter("video[$serverId] = '<iframe class=\"player_conte\" src=\"")
                .substringBefore("\"")
                .replace("/jkokru.php?u=", "http://ok.ru/videoembed/")
                .replace("/jkvmixdrop.php?u=", "https://mixdrop.ag/e/")
                .replace("/jksw.php?u=", "https://sfastwish.com/e/")
                .replace("/jk.php?u=", "$baseUrl/")
            Triple(url, lang, name)
        }

        return jsLinks + htmlLinks
    }

    /*--------------------------------Video extractors------------------------------------*/
    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val jkanimeExtractor by lazy { JkanimeExtractor(client, headers, baseUrl) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val hosters = getVideoLinks(document).mapNotNull { (link, lang, name) ->
            val url = link.toHttpUrlOrNull() ?: document.location().toHttpUrl().resolve(link) ?: return@mapNotNull null
            val server = Server.find(url, name)
            Hoster(
                hosterUrl = url.toString(),
                hosterName = "${server?.label ?: name.ifEmpty { url.host }} $lang".trim(),
                internalData = server?.name.orEmpty(),
            )
        }

        // Only the preferred few load before the player opens
        return hosters.sortHosters().mapIndexed { index, hoster ->
            Hoster(
                hosterUrl = hoster.hosterUrl,
                hosterName = hoster.hosterName,
                internalData = hoster.internalData,
                lazy = index >= EAGER_HOSTERS,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val name = hoster.hosterName
        val lang = name.substringAfterLast(' ', "").takeIf { it.startsWith("[") }.orEmpty()
        val prefix = if (lang.isEmpty()) "" else "$lang "
        val server = Server.entries.firstOrNull { it.name == hoster.internalData }
        return when (server) {
            Server.DESUKA -> jkanimeExtractor.desukaVideos(url, name)
            Server.NOZOMI -> jkanimeExtractor.nozomiVideos(url, name)
            Server.DESU -> jkanimeExtractor.desuVideos(url, name)
            Server.MAGI -> jkanimeExtractor.magiVideos(url, name)
            Server.MEDIAFIRE -> jkanimeExtractor.mediafireVideos(url, name)
            Server.OKRU -> okruExtractor.videosFromUrl(url, lang)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url) { "${prefix}StreamWish - $it" }
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url) { "${prefix}VidHide - $it" }
            Server.MEGA -> megaExtractor.videosFromUrl(url, prefix)
            else -> withContext(Dispatchers.IO) { blockingVideoList(server, url, name, prefix) }
        }
    }

    private fun blockingVideoList(server: Server?, url: String, name: String, prefix: String): List<Video> = when (server) {
        Server.VOE -> voeExtractor.videosFromUrl(url, prefix)
        // Byse only plays from its embed page
        Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.replace("/d/", "/e/"), "${prefix}Filemoon - ", headers)
        Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url, "${prefix}StreamTape")
        Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers, prefix)
        Server.MIXDROP -> mixDropExtractor.videosFromUrl(url, prefix = prefix)
        Server.DOODSTREAM -> doodExtractor.videosFromUrl(url.replace("d-s.io", "dsvplay.com"), "${prefix}DoodStream")
        else -> universalExtractor.videosFromUrl(url, headers, prefix = name)
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.serverPref
        val lang = preferences.langPref
        return sortedWith(
            compareByDescending<Hoster> { lang in it.hosterName }
                .thenByDescending { hoster -> Server.entries.any { it.name == hoster.internalData && it.label == server } },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.qualityPref
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("Por estrenar") -> SAnime.ONGOING
        statusString.contains("En emision") -> SAnime.ONGOING
        statusString.contains("Concluido") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto no incluye filtros"),
        GenreFilter(),
        LetterFilter(),
        DemographyFilter(),
        CategoryFilter(),
        TypeFilter(),
        StateFilter(),
        AnimeFilter.Header("Busqueda por año"),
        YearFilter(),
        SeasonFilter(),
        AnimeFilter.Header("Filtros de ordenamiento"),
        OrderByFilter(),
        SortModifiers(),
        AnimeFilter.Separator(),
        DayFilter(),
    )

    private val SharedPreferences.qualityPref by preferences.delegate(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
    private val SharedPreferences.serverPref by preferences.delegate(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
    private val SharedPreferences.langPref by preferences.delegate(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)
    private val SharedPreferences.episodeInfoPref by preferences.delegate(PREF_EPISODES_INFO, "0")

    private fun SharedPreferences.clearOldPrefs(): SharedPreferences {
        val server = getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        if (server !in SERVER_LIST) {
            edit()
                .putString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
                .apply()
        }
        return this
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            title = "Preferred language",
            entries = LANGUAGE_LIST,
            entryValues = LANGUAGE_LIST,
            default = PREF_LANGUAGE_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_EPISODES_INFO,
            title = "Episode info",
            entries = EPISODES_INFO.keys.toList(),
            entryValues = EPISODES_INFO.values.toList(),
            default = "0",
            summary = "%s",
        )
    }
}
