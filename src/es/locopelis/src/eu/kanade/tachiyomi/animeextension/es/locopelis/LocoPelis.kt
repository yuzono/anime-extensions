package eu.kanade.tachiyomi.animeextension.es.locopelis

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class LocoPelis :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // The player endpoints answer 429 to bursts of requests.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder {
        val siteHost = baseUrl.toHttpUrl().host
        return rateLimit(4) { it.host == siteHost && it.pathSegments.first() == "player" }
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(POPULAR_PATH, page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(LATEST_PATH, page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = "$baseUrl/buscar/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build()
            return client.get(url).useAsJsoup().toAnimesPage()
        }

        val path = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        return getListing(path.ifEmpty { POPULAR_PATH }, page)
    }

    override fun getFilterList(): AnimeFilterList = getLocoPelisFilters()

    private suspend fun getListing(path: String, page: Int): AnimesPage {
        val url = if (page > 1) "$baseUrl/${path.removeSuffix("/")}/page/$page/" else "$baseUrl/$path"
        return client.get(url).useAsJsoup().toAnimesPage()
    }

    private fun Document.toAnimesPage() = AnimesPage(
        animes = select("ul.peliculas li.peli_bx").toSAnimeList(),
        hasNextPage = selectFirst(".pagination-locopelis .page-item.active + .page-item:not(.nav-endpoint)") != null,
    )

    private fun Elements.toSAnimeList(): List<SAnime> = mapNotNull { element ->
        val link = element.selectFirst(".peli_img_img a[href]") ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = element.selectFirst(".titpeli")!!.text()
            thumbnail_url = link.selectFirst("img")?.absUrl("src")
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodeList(anime.url) else episodes,
        )
    }

    private fun Document.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = selectFirst("h1.movie-title")!!.text()
        thumbnail_url = selectFirst("#primaryimage")?.absUrl("src") ?: anime.thumbnail_url
        genre = select(".movie-pills .pill-genre, #tags .movie-tag-pill")
            .map { it.text().removePrefix("#") }
            .distinct()
            .joinToString()
            .ifEmpty { null }
        author = selectFirst(".director-name")?.text()
        artist = select(".actor-name").eachText().take(6).joinToString().ifEmpty { null }
        status = SAnime.COMPLETED
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            selectFirst("#sinopsis")?.text()?.let(::append)
            val extra = listOf(
                "Título alternativo" to selectFirst(".movie-original-title > span:not(.alt-badge)"),
                "Año" to selectFirst(".pill-year"),
                "Duración" to selectFirst(".pill-duration"),
                "Idioma" to selectFirst(".pill-lang"),
                "País" to selectFirst(".pill-country"),
            ).filter { (_, element) -> element?.hasText() == true }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n") { (label, element) -> "$label: ${element!!.text()}" })
            }
        }
        initialized = true
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(baseUrl + anime.url).useAsJsoup()
            .select("#recommended-movies li.peli_bx")
            .toSAnimeList()
        return if (animes.isEmpty()) emptyList() else listOf(Related("Recomendadas", animes))
    }

    // ============================== Episodes ==============================

    private fun Document.toEpisodeList(animeUrl: String): List<SEpisode> = listOf(
        SEpisode.create().apply {
            url = animeUrl
            name = "Película"
            episode_number = 1F
            // video:release_date is the film's premiere, not when the site added it.
            date_upload = DATE_FORMAT.tryParse(selectFirst("meta[property=og:updated_time]")?.attr("content"))
        },
    )

    // ============================ Video Links =============================

    // The tabs only say "Opción 1", "Opción 2", so each embed URL is looked up here to name its server.
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(baseUrl + episode.url).useAsJsoup()
        .select("iframe[id^=player-iframe]")
        .map { it.playerUrl() }
        .parallelCatchingMapNotNull { playerUrl ->
            val embedUrl = getEmbedUrl(playerUrl) ?: return@parallelCatchingMapNotNull null
            val server = Server.fromUrl(embedUrl) ?: return@parallelCatchingMapNotNull null
            Hoster(hosterUrl = embedUrl, hosterName = server.label)
        }

    // Only the first player has a src, the others are lazy loaded.
    private fun Element.playerUrl(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    private suspend fun getEmbedUrl(playerUrl: String): String? {
        val clickParams = client.get(playerUrl, CacheControl.FORCE_NETWORK).useAsJsoup().scriptParams("ks:")
        val loaderUrl = playerUrl.toHttpUrl().newBuilder().query(null)
            .addQueryParameter("h", clickParams.getValue("h"))
            .addQueryParameter("ver", "si")
            .addQueryParameter("kt", clickParams.getValue("kt"))
            .addQueryParameter("ks", clickParams.getValue("ks"))
            .build()

        val payload = client.get(loaderUrl, CacheControl.FORCE_NETWORK).useAsJsoup().scriptParams("_lpPayload")
        val body = FormBody.Builder().apply {
            listOf("h", "t", "s").forEach { add(it, payload.getValue(it)) }
        }.build()
        val apiUrl = loaderUrl.resolve("api.php")!!

        repeat(API_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(API_RETRY_DELAY)
            val player = requestPlayer(apiUrl, body)
            if (player.status != STATUS_PENDING) return player.url?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private suspend fun requestPlayer(url: HttpUrl, body: FormBody): PlayerDto {
        val apiHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        return client.post(url, apiHeaders, body).parseAs()
    }

    private fun Document.scriptParams(marker: String): Map<String, String> = SCRIPT_PARAM_REGEX
        .findAll(selectFirst("script:containsData($marker)")!!.data())
        .associate { it.groupValues[1] to it.groupValues[2] }

    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.fromUrl(url)) {
            Server.BYSE -> filemoonExtractor.videosFromUrl(url.toByseEmbedUrl(), "Byse - ")
            Server.DOOD -> doodExtractor.videosFromUrl(url)
            Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url)
            Server.OKRU -> okruExtractor.videosFromUrl(url)
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url)
            null -> emptyList()
        }
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toByseEmbedUrl(): String {
        val url = toHttpUrl()
        if (url.pathSegments.first() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName == server }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private enum class Server(val label: String, private val hosts: List<String>) {
        BYSE("Byse", listOf("byse", "filemoon")),
        DOOD("DoodStream", listOf("dood", "playmogo", "my3cloud", "d000d", "ds2play")),
        STREAMTAPE("StreamTape", listOf("streamtape", "stape")),
        OKRU("Okru", listOf("ok.ru", "okru")),
        VIDHIDE("StreamHideVid", listOf("vidhide", "streamhide", "guccihide", "streamvid")),
        ;

        companion object {
            fun fromUrl(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                return entries.firstOrNull { server -> server.hosts.any { it in host } }
            }
        }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val POPULAR_PATH = "pelicula/peliculas-mas-vistas"
        private const val LATEST_PATH = "pelicula/ultimas-peliculas"

        private const val STATUS_PENDING = 2
        private const val API_ATTEMPTS = 4
        private const val API_RETRY_DELAY = 2000L

        private val SCRIPT_PARAM_REGEX = Regex("""(\w+): "([^"]*)"""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = Server.BYSE.label
        private val SERVER_LIST = Server.entries.map { it.label }.toTypedArray()

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}
