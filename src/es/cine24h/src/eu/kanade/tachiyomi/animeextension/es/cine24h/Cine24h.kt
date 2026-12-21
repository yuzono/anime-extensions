package eu.kanade.tachiyomi.animeextension.es.cine24h

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Cine24h :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimePage(listingUrl("estrenos", page))

    // =============================== Latest ===============================

    // An empty search lists movies and series together, newest first
    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimePage(searchUrl("", page))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) return fetchAnimePage(searchUrl(query.trim(), page))

        val path = filters.firstInstanceOrNull<GenreFilter>()?.selected
            ?: filters.firstInstanceOrNull<YearFilter>()?.selected
            ?: filters.firstInstanceOrNull<TypeFilter>()?.selected
            ?: return getPopularAnime(page)
        return fetchAnimePage(listingUrl(path, page))
    }

    override fun getFilterList() = AnimeFilterList(
        HeaderFilter("Los filtros no se combinan: se usa Género, si no Año, si no Tipo"),
        HeaderFilter("La búsqueda por texto ignora los filtros"),
        TypeFilter(),
        GenreFilter(),
        YearFilter(),
    )

    private fun listingUrl(path: String, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments(path)
        .apply { if (page > 1) addPathSegments("page/$page") }
        .addPathSegment("")
        .build()

    private fun searchUrl(query: String, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .apply { if (page > 1) addPathSegments("page/$page/") }
        .addQueryParameter("s", query)
        .build()

    private suspend fun fetchAnimePage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("main ul.MovieList li.TPostMv article.TPost").mapNotNull { it.toSAnime() }
        val hasNextPage = document.selectFirst(".nav-links a.next") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.toSAnime(): SAnime? {
        val link = selectFirst("> a[href]") ?: return null
        val name = link.selectFirst("h2")?.text()?.ifEmpty { null }
            ?: selectFirst(".TPMvCn .Title")?.text()?.ifEmpty { null }
            ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = name
            thumbnail_url = link.selectFirst(".Image img")?.imageUrl()
            genre = select(".TPMvCn .Genre a").joinToString { it.text() }.ifEmpty { null }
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
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        val single = document.selectFirst("article.TPost.Single")
        title = single?.selectFirst("h1.Title")?.text()?.ifEmpty { null } ?: anime.title
        thumbnail_url = single?.selectFirst(".Image img")?.imageUrl() ?: anime.thumbnail_url
        // The details page lists no genres: keep the ones from the listing card
        genre = anime.genre
        val subTitle = single?.selectFirst("h2.SubTitle")
        status = if (document.isSeries()) {
            when (subTitle?.selectFirst(".Qlty")?.text()?.lowercase()) {
                "returning series", "in production" -> SAnime.ONGOING
                "ended" -> SAnime.COMPLETED
                "canceled" -> SAnime.CANCELLED
                else -> SAnime.UNKNOWN
            }
        } else {
            SAnime.COMPLETED
        }
        description = buildString {
            single?.selectFirst(".Description")?.text()?.let(::append)
            val info = listOfNotNull(
                single?.selectFirst(".Info .Date")?.text()?.ifEmpty { null }?.let { "Año: $it" },
                single?.selectFirst(".Info .Time")?.text()?.ifEmpty { null }?.let { "Duración: $it" },
                single?.selectFirst(".Info .Rank")?.text()?.ifEmpty { null }?.let { "Puntuación: $it" },
            )
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString(" · "))
            }
            val originalTitle = subTitle?.takeUnless { document.isSeries() }?.text()
            if (!originalTitle.isNullOrEmpty() && originalTitle != title) {
                if (isNotEmpty()) append("\n")
                append("Título original: $originalTitle")
            }
        }.ifEmpty { null }
        initialized = true
    }

    private fun Document.isSeries() = selectFirst(".AABox .TPTblCn") != null ||
        location().toHttpUrlOrNull()?.pathSegments?.firstOrNull() == "series"

    // ============================== Episodes ==============================

    private fun parseEpisodes(document: Document, anime: SAnime): List<SEpisode> {
        if (!document.isSeries()) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "PELÍCULA"
                    episode_number = 1F
                },
            )
        }

        var counter = 1F
        return document.select(".AABox").flatMapIndexed { index, season ->
            val seasonNumber = season.selectFirst(".Title")?.text()
                ?.let { SEASON_REGEX.find(it)?.value }
                ?: (index + 1).toString()
            season.select(".TPTblCn tr").mapNotNull { row ->
                val link = row.selectFirst(".MvTbTtl a[href]") ?: return@mapNotNull null
                val number = row.selectFirst(".Num")?.text()?.ifEmpty { null }
                    ?: EPISODE_REGEX.find(link.text())?.groupValues?.get(1)
                    ?: return@mapNotNull null
                SEpisode.create().apply {
                    setUrlWithoutDomain(link.absUrl("href"))
                    name = "T$seasonNumber - E$number"
                    episode_number = counter++
                    date_upload = dateFormat.tryParse(row.selectFirst(".MvTbTtl span")?.text())
                }
            }
        }.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode)
        val document = client.get(episodeUrl).useAsJsoup()
        val siteHost = episodeUrl.toHttpUrl().host
        val embedHeaders = headersBuilder().set("Referer", episodeUrl).build()

        val options = document.select(".optns-bx .drpdn").flatMap { group ->
            val language = group.selectFirst("> button span")?.ownText()?.uppercase().orEmpty()
            group.select("li[data-src]").mapNotNull { option ->
                val embedUrl = runCatching {
                    String(Base64.decode(option.attr("data-src"), Base64.DEFAULT))
                }.getOrNull()?.toHttpUrlOrNull() ?: return@mapNotNull null
                language to embedUrl
            }
        }

        val players = options.parallelCatchingMapNotNull { (language, embedUrl) ->
            // Only the site's own embed pages get the episode url as Referer
            val playerUrl = client.get(embedUrl, if (embedUrl.host == siteHost) embedHeaders else headers).useAsJsoup()
                .selectFirst("iframe[src]")?.absUrl("src")
                ?.takeIf { it.toHttpUrlOrNull() != null && !it.endsWith("/null") }
                ?: return@parallelCatchingMapNotNull null
            val server = Server.fromUrl(playerUrl)
            if (server == Server.DEAD) return@parallelCatchingMapNotNull null
            Player(language, server, playerUrl)
        }

        val counts = players.groupingBy { it.language to it.server }.eachCount()
        val seen = mutableMapOf<Pair<String, Server>, Int>()
        return players.map { player ->
            val key = player.language to player.server
            val index = seen.getOrElse(key) { 0 } + 1
            seen[key] = index
            val label = buildString {
                if (player.language.isNotEmpty()) append("[${player.language}] ")
                append(player.server.label)
                if (counts.getValue(key) > 1) append(" $index")
            }
            Hoster(
                hosterUrl = player.url,
                hosterName = label,
                internalData = HosterData(player.server.name, player.language).toJsonString(),
                // The fallback extractor loads the page in a WebView, so only run it when picked
                lazy = player.server == Server.OTHER,
            )
        }
    }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val data = hoster.internalData.parseAs<HosterData>()
        val url = hoster.hosterUrl
        val prefix = if (data.language.isNotEmpty()) "[${data.language}] " else ""
        when (Server.valueOf(data.server)) {
            Server.DOOD -> doodExtractor.videosFromUrl(url, prefix.trim().ifEmpty { null })
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url, "${prefix}Filemoon - ")
            Server.LULU -> luluExtractor.videosFromUrl(url, prefix)
            Server.VIDGUARD -> vidGuardExtractor.videosFromUrl(url, prefix)
            Server.VOE -> voeExtractor.videosFromUrl(url, prefix)
            Server.OTHER -> universalExtractor.videosFromUrl(url, headers, prefix = prefix)
            Server.DEAD -> emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        // A server that is no longer listed, such as Fastream, falls back to the default
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!.takeIf { it in SERVER_LIST } ?: PREF_SERVER_DEFAULT
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith("[$language]") }
                .thenByDescending { it.hosterName.contains(server, ignoreCase = true) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Utilities ==============================

    private fun Element.imageUrl(): String? = sequenceOf("data-src", "data-lazy-src", "src")
        .map { absUrl(it) }
        .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }
        ?.replace(TMDB_SIZE_REGEX, "/w500/")

    private class Player(val language: String, val server: Server, val url: String)

    @Serializable
    private class HosterData(val server: String, val language: String)

    private enum class Server(val label: String, val domains: List<String>) {
        VOE("Voe", listOf("voe")),
        FILEMOON("Filemoon", listOf("filemoon", "moonplayer")),
        DOOD("Doodstream", listOf("dood", "ds2play", "d-s.io", "dsvplay", "vide0", "doply", "d000d")),
        LULU("Lulustream", listOf("lulustream", "luluvdo", "luplaylu")),
        VIDGUARD("VidGuard", listOf("listeamed", "vembed", "bembed", "vgfplay", "vidguard")),
        DEAD("", listOf("hqq.", "netu", "openload", "jetload", "gounlimited", "uptostream")),
        OTHER("Otro", emptyList()),
        ;

        companion object {
            fun fromUrl(url: String): Server {
                val host = url.toHttpUrlOrNull()?.host ?: return OTHER
                return entries.firstOrNull { server -> server.domains.any { host.contains(it) } } ?: OTHER
            }
        }
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Idioma preferido"
            entries = LANGUAGE_ENTRIES
            entryValues = LANGUAGE_VALUES
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Servidor preferido"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Calidad preferida"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private val SEASON_REGEX = Regex("""\d+(?=\D*$)""")
        private val EPISODE_REGEX = Regex("""\d+x(\d+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val TMDB_SIZE_REGEX = Regex("""/w\d+/""")

        private val dateFormat = SimpleDateFormat("d MMMM, yyyy", Locale.forLanguageTag("es"))

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "LAT"
        private val LANGUAGE_ENTRIES = arrayOf("Latino", "Castellano", "Subtitulado")
        private val LANGUAGE_VALUES = arrayOf("LAT", "ESP", "SUB")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf("Voe", "Filemoon", "Doodstream", "Lulustream", "VidGuard")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")
    }
}
