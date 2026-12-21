package eu.kanade.tachiyomi.animeextension.es.asialiveaction

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.vkextractor.VkExtractor
import eu.kanade.tachiyomi.animeextension.es.asialiveaction.extractors.VidaraExtractor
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar

@Source
abstract class AsiaLiveAction :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = "$baseUrl/navegacion/".toHttpUrl().newBuilder()
            .addPage(page)
            .build()
        return client.get(url).useAsJsoup().toAnimesPage(page)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
        } else {
            "$baseUrl/navegacion/".toHttpUrl().newBuilder().apply {
                filters.filterIsInstance<UrlFilter>().forEach { it.addTo(this) }
            }
        }.addPage(page).build()

        return client.get(url).useAsJsoup().toAnimesPage(page)
    }

    override fun getFilterList() = getFilters()

    private fun HttpUrl.Builder.addPage(page: Int) = apply {
        if (page > 1) addQueryParameter("pagina", page.toString())
    }

    private fun Document.toAnimesPage(page: Int): AnimesPage {
        val animes = select("ul.navegacion-grid li").mapNotNull(::animeFromElement)
        // Browse pages end with a "next" arrow, search pages only list page numbers
        val hasNextPage = selectFirst(".paginado a:has(i.fa-angle-right)") != null ||
            select(".paginado a").any { (it.text().toIntOrNull() ?: 0) > page }
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst("a[href]") ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = element.selectFirst("h5")?.text()?.takeIf { it.isNotEmpty() }
                ?: return null
            thumbnail_url = element.selectFirst("img")?.imageUrl()
            if (url.startsWith("/pelicula/")) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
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
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    private fun detailsParse(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h2.Title, h1.Title")?.text()?.takeIf { it.isNotEmpty() } ?: anime.title
        thumbnail_url = document.selectFirst("div.Poster")?.attr("style")?.extractBackgroundUrl()
            ?: document.selectFirst("figure img")?.imageUrl()?.getHdImg()
            ?: anime.thumbnail_url
        description = document.select("section article > p")
            .joinToString("\n\n") { it.text() }
            .takeIf { it.isNotEmpty() }
        genre = document.select("footer a.tag").joinToString { it.text() }.takeIf { it.isNotEmpty() }
        artist = document.select("#elenco .actor-nm").joinToString { it.text() }.takeIf { it.isNotEmpty() }
        val statusElement = document.selectFirst(".categorias .estado")
        val statusText = "${statusElement?.className()} ${statusElement?.text()}".lowercase()
        status = when {
            "finalizado" in statusText -> SAnime.COMPLETED
            "publicacion" in statusText || "publicación" in statusText -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        update_strategy = if (anime.url.startsWith("/pelicula/")) AnimeUpdateStrategy.ONLY_FETCH_ONCE else anime.update_strategy
        initialized = true
    }

    private fun episodesParse(document: Document): List<SEpisode> = document.select("div.lista-episodios div.episodio-unico")
        .mapNotNull(::episodeFromElement)
        .reversed()

    private fun episodeFromElement(element: Element): SEpisode? {
        val link = element.selectFirst("a[href]") ?: return null
        val label = element.selectFirst("b.numero-episodio")?.text().orEmpty()
        return SEpisode.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            if (url.startsWith("/f/")) {
                // Movies have one entry whose label lists its languages
                name = "Película"
                episode_number = 1F
                scanlator = label.takeIf { it.isNotEmpty() }
            } else {
                name = label.ifEmpty { "Episodio" }
                episode_number = EPISODE_NUMBER_REGEX.find(label)?.value?.toFloatOrNull() ?: 1F
            }
            date_upload = element.selectFirst("span.publicado")?.text()?.parseRelativeDate() ?: 0L
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        val hosters = document.select("div.tab-idioma").flatMap { tab ->
            val language = tab.selectFirst("span[class*=idioma-]")?.text().orEmpty()
            tab.select("a[data-src]").mapNotNull { option ->
                val url = option.absUrl("data-src").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val server = Server.fromUrl(url) ?: return@mapNotNull null
                HosterInfo(url, language, server)
            }
        }.distinctBy { it.url }

        val preferredLanguage = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return hosters
            .sortedWith(
                compareByDescending<HosterInfo> { it.language.equals(preferredLanguage, true) }
                    .thenByDescending { it.server.label.equals(preferredServer, true) },
            )
            .mapIndexed { index, info ->
                Hoster(
                    hosterUrl = info.url,
                    hosterName = listOf(info.language, info.server.label)
                        .filter { it.isNotEmpty() }
                        .joinToString(" - "),
                    internalData = info.server.name,
                    // Load the preferred servers at once, the rest when picked
                    lazy = index >= EAGER_HOSTERS,
                )
            }
    }

    private class HosterInfo(val url: String, val language: String, val server: Server)

    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.entries.firstOrNull { it.name == hoster.internalData }) {
            Server.VK -> vkExtractor.videosFromUrl(url)
            Server.OKRU -> okruExtractor.videosFromUrl(url)
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url, referer = "$baseUrl/")
            Server.VIDMOLY -> vidMolyExtractor.videosFromUrl(url)
            Server.VIDARA -> vidaraExtractor.videosFromUrl(url)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish - $it" })
            Server.FILELIONS -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "FileLions - $it" })
            Server.VIDGUARD -> vidGuardExtractor.videosFromUrl(url)
            null -> emptyList()
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private enum class Server(val label: String, private val hosts: List<String>) {
        VK("Vk", listOf("vkvideo", "vk.com", "vk.ru")),
        OKRU("Okru", listOf("ok.ru", "okru")),
        FILEMOON("Filemoon", listOf("filemoon", "moonplayer", "byse")),
        VIDMOLY("VidMoly", listOf("vidmoly")),
        VIDARA("Vidara", listOf("vidara")),
        STREAMWISH("StreamWish", listOf("wishembed", "streamwish", "strwish", "wish")),
        FILELIONS("FileLions", listOf("filelions", "lion")),
        VIDGUARD("VidGuard", listOf("vidguard", "vembed", "guard", "listeamed", "bembed", "vgfplay")),
        ;

        companion object {
            fun fromUrl(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return null
                return entries.firstOrNull { server -> server.hosts.any { it in host } }
            }
        }
    }

    // ============================= Utilities ==============================
    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }.takeIf { it.isNotEmpty() }

    private fun String.getHdImg(): String = TMDB_SIZE_REGEX.replace(this, "$1w500$3")

    private fun String.extractBackgroundUrl(): String? {
        val path = BACKGROUND_URL_REGEX.find(this)?.groupValues?.get(2) ?: return null
        return baseUrl.toHttpUrl().resolve(path)?.toString()
    }

    private fun String.parseRelativeDate(): Long {
        val match = RELATIVE_DATE_REGEX.find(lowercase()) ?: return 0L
        val amount = match.groupValues[1].toIntOrNull() ?: 1
        val unit = match.groupValues[2]
        val field = when {
            unit.startsWith("segundo") -> Calendar.SECOND
            unit.startsWith("minuto") -> Calendar.MINUTE
            unit.startsWith("hora") -> Calendar.HOUR_OF_DAY
            unit.startsWith("día") || unit.startsWith("dia") -> Calendar.DAY_OF_MONTH
            unit.startsWith("semana") -> Calendar.WEEK_OF_YEAR
            unit.startsWith("mes") -> Calendar.MONTH
            unit.startsWith("año") || unit.startsWith("ano") -> Calendar.YEAR
            else -> return 0L
        }
        return Calendar.getInstance().apply { add(field, -amount) }.timeInMillis
    }

    // ============================ Preferences =============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Idioma preferido"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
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

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "Subtitulado"
        private val LANGUAGE_LIST = arrayOf("Subtitulado", "Doblado", "Audio Latino", "Audio Español")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vk"
        private val SERVER_LIST = Server.entries.map { it.label }.toTypedArray()

        private const val EAGER_HOSTERS = 2

        private val EPISODE_NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")
        private val TMDB_SIZE_REGEX = Regex("""(https://image\.tmdb\.org/t/p/)([\w_]+)(/\S*)""")
        private val BACKGROUND_URL_REGEX = Regex("""url\((['"]?)(.+?)\1\)""")
        private val RELATIVE_DATE_REGEX = Regex("""hace\s+(\d+|una?)\s+(\p{L}+)""")
    }
}
