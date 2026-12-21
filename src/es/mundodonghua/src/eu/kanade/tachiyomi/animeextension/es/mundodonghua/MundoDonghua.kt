package eu.kanade.tachiyomi.animeextension.es.mundodonghua

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import keiyoushi.lib.autoUnpacker
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class MundoDonghua :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private fun popularAnimeSelector() = "div.md-card-grid > div.md-card > a"

    private fun popularRequest(page: Int) = GET("$baseUrl/lista-donghuas/$page")

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.selectFirst(".md-card-title")?.text().orEmpty()
        thumbnail_url = element.selectFirst("div.md-card-img img")?.attr("abs:src")
    }

    private fun popularAnimeNextPageSelector() = "nav.md-pagination > a:last-of-type"

    private fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    private fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element).apply {
        url = url.replace("/ver/", "/donghua/").substringBeforeLast("/")
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET("$baseUrl/lista-episodios/$page")

    private fun latestUpdatesSelector() = popularAnimeSelector()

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

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.thumbnail_url = document.selectFirst("div.md-detail-poster img")?.attr("abs:src")
        anime.title = document.selectFirst("h1.md-detail-title")?.text() ?: ""
        anime.description = document.selectFirst("p.md-detail-synopsis")?.text() ?: ""
        anime.genre = document.select("div.md-genres-block a.md-genre-tag").joinToString { it.text() }
        anime.status = parseStatus(
            document.selectFirst("span.md-emision-badge")?.text().orEmpty(),
        )
        return anime
    }

    private fun episodeListSelector() = "ul.md-episode-list li.md-episode-item a.md-ep-link"

    private fun episodesParse(document: Document): List<SEpisode> = document.select(episodeListSelector()).map { episodeFromElement(it) }

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        val epNum = element.attr("href").trimEnd('/').split("/").lastOrNull()?.toFloatOrNull() ?: 0f
        episode.setUrlWithoutDomain(element.absUrl("href"))
        episode.episode_number = epNum
        episode.name = "Episodio ${epNum.toString().removeSuffix(".0")}"
        return episode
    }

    private fun fetchUrls(text: String?): List<String> {
        if (text.isNullOrEmpty()) return listOf()
        return LINK_REGEX.findAll(text).map { it.value.trim().removeSurrounding("\"") }.toList()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val tasks = mutableListOf<suspend () -> List<Video>>()

        document.select("script").forEach { script ->
            val scriptData = script.data()
            if (scriptData.contains("eval(function(p,a,c,k,e")) {
                val unpack = autoUnpacker(scriptData) ?: return@forEach
                val urls = fetchUrls(unpack)

                if (unpack.contains("amagi_tab")) {
                    urls.forEach { url ->
                        tasks.add {
                            try {
                                VoeExtractor(client, headers).videosFromUrl(url)
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }
                // The default player (fmoon_play) is a Byse embed in its own script, without fmoon_tab
                val fmoonTab = unpack.contains("fmoon_tab")
                if (fmoonTab || unpack.contains("fmoon_play")) {
                    urls.filter { fmoonTab || it.isFilemoonUrl() }.forEach { url ->
                        tasks.add {
                            try {
                                val newHeaders = headers.newBuilder()
                                    .add("authority", url.toHttpUrl().host)
                                    .add("referer", "$baseUrl/")
                                    .add("Origin", "https://${url.toHttpUrl().host}")
                                    .build()
                                FilemoonExtractor(client).videosFromUrl(url.toEmbedUrl(), prefix = "Filemoon:", headers = newHeaders)
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }
                if (unpack.contains("vhide_tab")) {
                    urls.filter { it.contains("vidhide") }.forEach { url ->
                        tasks.add {
                            try {
                                val newHeaders = headers.newBuilder()
                                    .add("authority", url.toHttpUrl().host)
                                    .add("referer", "$baseUrl/")
                                    .add("Origin", baseUrl)
                                    .build()
                                VidHideExtractor(client, newHeaders).videosFromUrl(url) { "VidHide:$it" }
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }
                if (unpack.contains("swish_tab")) {
                    urls.filter { it.contains("embedwish") }.forEach { url ->
                        tasks.add {
                            try {
                                val newHeaders = headers.newBuilder()
                                    .add("referer", "$baseUrl/")
                                    .add("Origin", baseUrl)
                                    .build()
                                StreamWishExtractor(client, newHeaders).videosFromUrl(url, "StreamWish:")
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }
                if (unpack.contains("asura_tab")) {
                    urls.filter { it.contains("redirector") }.forEach { url ->
                        tasks.add {
                            try {
                                val newHeaders = headers.newBuilder()
                                    .add("authority", "www.mdnemonicplayer.xyz")
                                    .add("accept", "*/*")
                                    .add("Origin", baseUrl)
                                    .add("referer", "$baseUrl/")
                                    .build()
                                PlaylistUtils(client, newHeaders).extractFromHls(url, videoNameGen = { "Asura:$it" })
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }
                }
            }
        }

        return runBlocking {
            tasks.map { async { it() } }.awaitAll().flatten()
        }
    }

    // Byse is Filemoon's platform and rotates its hosts
    private fun String.isFilemoonUrl(): Boolean {
        val host = toHttpUrlOrNull()?.host ?: return false
        return host.startsWith("byse") || "filemoon" in host
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "VoeCDN")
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

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        return when {
            query.isNotBlank() -> GET("$baseUrl/busquedas/$query")
            genreFilter.state != 0 -> GET("$baseUrl/genero/${genreFilter.toUriPart()}")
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
                Pair("<Selecionar>", ""),
                Pair("Acción", "Acción"),
                Pair("Artes Marciales", "Artes Marciales"),
                Pair("Aventura", "Aventura"),
                Pair("Ciencia Ficción", "Ciencia Ficción"),
                Pair("Comedia", "Comedia"),
                Pair("Comida", "Comida"),
                Pair("Cultivación", "Cultivación"),
                Pair("Demonios", "Demonios"),
                Pair("Deportes", "Deportes"),
                Pair("Drama", "Drama"),
                Pair("Ecchi", "Ecchi"),
                Pair("Escolar", "Escolar"),
                Pair("Fantasía", "Fantasía"),
                Pair("Harem", "Harem"),
                Pair("Harem Inverso", "Harem Inverso"),
                Pair("Historico", "Historico"),
                Pair("Idols", "Idols"),
                Pair("Juegos", "Juegos"),
                Pair("Lucha", "Lucha"),
                Pair("Magia", "Magia"),
                Pair("Mechas", "Mechas"),
                Pair("Militar", "Militar"),
                Pair("Misterio", "Misterio"),
                Pair("Música", "Música"),
                Pair("Por Definir", "Por Definir"),
                Pair("Psicológico", "Psicológico"),
                Pair("Reencarnación", "Reencarnación"),
                Pair("Romance", "Romance"),
                Pair("Seinen", "Seinen"),
                Pair("Shojo", "Shojo"),
                Pair("Shonen", "Shonen"),
                Pair("Sobrenatural", "Sobrenatural"),
                Pair("Sucesos de la Vida", "Sucesos de la Vida"),
                Pair("Superpoderes", "Superpoderes"),
                Pair("Suspenso", "Suspenso"),
                Pair("Terror", "Terror"),
                Pair("Vampiros", "Vampiros"),
                Pair("Viaje a Otro Mundo", "Viaje a Otro Mundo"),
                Pair("Videojuegos", "Videojuegos"),
                Pair("Zombis", "Zombis"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(popularAnimeSelector()).map {
            popularAnimeFromElement(it)
        }
        val hasNextPage = document.select(popularAnimeNextPageSelector()).first() != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun latestParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(latestUpdatesSelector()).map {
            latestUpdatesFromElement(it)
        }
        val hasNextPage = document.select(latestUpdatesNextPageSelector()).first() != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(searchAnimeSelector()).map {
            searchAnimeFromElement(it)
        }
        val hasNextPage = document.select(searchAnimeNextPageSelector()).first() != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("en emisión", ignoreCase = true) -> SAnime.ONGOING
        statusString.contains("finalizada", ignoreCase = true) -> SAnime.COMPLETED
        statusString.contains("cancelada", ignoreCase = true) -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val qualities = arrayOf(
            "VoeCDN",
            "Filemoon:1080p",
            "Filemoon:720p",
            "Filemoon:480p",
            "Asura:1080p",
            "Asura:720p",
            "Asura:480p",
            "VidHide:1080p",
            "VidHide:720p",
            "VidHide:480p",
            "StreamWish:1080p",
            "StreamWish:720p",
            "StreamWish:480p",
        )
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = qualities
            entryValues = qualities
            setDefaultValue("VoeCDN")
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    companion object {
        private val LINK_REGEX = Regex("(http|ftp|https)://([\\w_-]+(?:\\.[\\w_-]+)+)([\\w.,@?^=%&:/~+#-]*[\\w@?^=%&/~+#-])")
    }
}
