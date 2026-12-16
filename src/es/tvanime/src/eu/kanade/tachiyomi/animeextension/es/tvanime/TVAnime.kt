package eu.kanade.tachiyomi.animeextension.es.tvanime

import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class TVAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(5)

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalog("$baseUrl/directorio?sort=rating&page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(baseUrl).useAsJsoup()
        val animes = document.select("a.home-episode-card").map(::animeFromEpisodeCard).distinctBy { it.url }
        return AnimesPage(animes, hasNextPage = false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/directorio".toHttpUrl().newBuilder()
            .applyFilters(filters)
            .apply { if (query.isNotBlank()) addQueryParameter("q", query.trim()) }
            .addQueryParameter("page", page.toString())
            .build()
        return catalog(url.toString())
    }

    override fun getFilterList() = filterList(intl)

    private suspend fun catalog(url: String): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(".catalog-grid article.anime-card").map(::animeFromCard)
        val hasNextPage = document.selectFirst(".catalog-pagination a:contains(›)") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromCard(card: Element) = SAnime.create().apply {
        val link = card.selectFirst(".anime-card-title a")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.text()
        thumbnail_url = card.selectFirst(".anime-card-image img")?.absUrl("src")
    }

    // Episode cards show a screenshot, but their fallback image is the series cover.
    private fun animeFromEpisodeCard(card: Element) = SAnime.create().apply {
        val episodeUrl = card.absUrl("href").toHttpUrl()
        url = "/anime/${episodeUrl.pathSegments[1]}"
        title = card.attr("aria-label").substringBeforeLast(" - Episodio")
        thumbnail_url = card.selectFirst("img")?.attr("onerror")?.let(COVER_FALLBACK_REGEX::find)?.groupValues?.get(1)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetails(document) else anime,
            episodes = if (fetchEpisodes) episodeList(anime, document) else episodes,
        )
    }

    private fun animeDetails(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst("h1.anime-title")!!.text()
        thumbnail_url = document.selectFirst(".anime-poster img")?.absUrl("src")
        genre = document.select(".anime-genres a").joinToString { it.text() }
        status = when (document.selectFirst(".anime-status")?.text()?.lowercase()) {
            "en emisión" -> SAnime.ONGOING
            "finalizado" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            document.selectFirst(".anime-synopsis")?.wholeText()?.trim()?.let { append(it) }
            document.selectFirst(".anime-title-japanese")?.text()?.takeIf(String::isNotEmpty)?.let {
                append("\n\n${intl.format("original_title", it)}")
            }
            document.select(".anime-meta span").map { it.text() }.filter { it.isNotEmpty() && it != "•" }
                .takeIf { it.isNotEmpty() }
                ?.let { append("\n\n${it.joinToString(" • ")}") }
        }
    }

    // The detail page only carries the first 50 episodes; the rest come in one page per range.
    private suspend fun episodeList(anime: SAnime, document: Document): List<SEpisode> {
        val ranges = document.select("select[data-episode-range] option").mapNotNull { it.attr("value").toIntOrNull() }
        val otherPages = ranges.filter { it > 1 }.parallelMap { range ->
            client.get("$baseUrl${anime.url}/episodes/$range").useAsJsoup()
        }
        return (listOf(document) + otherPages)
            .flatMap { it.select("a.episode-card") }
            .map(::episodeFromCard)
            .distinctBy { it.url }
            .sortedByDescending { it.episode_number }
    }

    private fun episodeFromCard(card: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(card.absUrl("href"))
        name = card.selectFirst(".episode-card-body strong")!!.text()
        episode_number = card.selectFirst(".episode-number")?.text()?.removePrefix("E")?.toFloatOrNull()
            ?: url.substringAfterLast("-").toFloatOrNull()
            ?: 0F
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()
        val players = document.select(".watch-server[data-server-url]").mapNotNull { button ->
            val language = button.attr("data-server-language").ifEmpty { "SUB" }
            hoster(button.attr("data-server-url"), language, button.attr("data-server-name"))
        }
        // Download mirrors on MEGA's services stream straight from the file, without an embed player.
        val downloads = document.select(".episode-downloads .download-language-group").flatMap { group ->
            val language = group.selectFirst(".download-language-badge")?.ownText().orEmpty().ifEmpty { "SUB" }
            group.select("a.download-item[href]").mapNotNull { link ->
                val url = link.attr("href")
                val server = Server.from(url)?.takeIf { it in DOWNLOAD_SERVERS } ?: return@mapNotNull null
                hoster(url, language, intl.format("download_server", server.label))
            }
        }
        return players + downloads
    }

    private fun hoster(url: String, language: String, name: String): Hoster? {
        val server = Server.from(url) ?: return null
        return Hoster(
            hosterUrl = url,
            hosterName = "$language ${name.ifEmpty { server.label }}",
            internalData = server.name,
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val prefix = "${hoster.hosterName.substringBefore(' ')} "
        return when (Server.valueOf(hoster.internalData)) {
            Server.HLS -> listOf(Video(videoUrl = url, videoTitle = "${prefix}HLS", headers = hlsPlayerHeaders(url)))
            Server.MEGA -> megaExtractor.videosFromUrl(url, prefix)
            Server.TRANSFER -> megaExtractor.videosFromTransferUrl(url, prefix)
            Server.BYSE -> filemoonExtractor.videosFromUrl(url, "${prefix}Byse:", headers)
            Server.VOE -> voeExtractor.videosFromUrl(url, prefix)
            Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers, prefix)
            Server.UPNSHARE -> upnShareVideos(url, prefix)
        }
    }

    // The HLS player only serves its segments to requests that look like they come from its own page.
    private fun hlsPlayerHeaders(url: String) = headers.newBuilder()
        .set("Referer", "https://${url.toHttpUrl().host}/")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Dest", "empty")
        .build()

    // UPNShare only hands out the address of its real player, which builds the stream in JavaScript.
    private suspend fun upnShareVideos(url: String, prefix: String): List<Video> {
        val shareUrl = url.toHttpUrl()
        val resolveUrl = "https://${shareUrl.host}/api/public/resolve".toHttpUrl().newBuilder()
            .addQueryParameter("file1", shareUrl.fragment.orEmpty())
            .addQueryParameter("host", shareUrl.host)
            .build()
        val resolveHeaders = headers.newBuilder()
            .set("Referer", "https://${shareUrl.host}/")
            .set("X-Forwarded-Host", shareUrl.host)
            .build()
        val playerUrl = client.get(resolveUrl, resolveHeaders).parseAs<UpnShareResolution>().url ?: return emptyList()
        return universalExtractor.videosFromUrl(playerUrl, headers, prefix = "${prefix}UPNShare ")
    }

    @Serializable
    private class UpnShareResolution(val url: String? = null)

    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // Byse rotates its domains (byselapuix.com, ...), so it is matched by name instead of by host.
    private enum class Server(val label: String, private val hosts: List<String>, private val hostPrefix: String? = null) {
        HLS("HLS", listOf("player.zilla-networks.com")),
        MEGA("Mega", listOf("mega.nz", "mega.co.nz")),
        TRANSFER("TransferIt", listOf("transfer.it")),
        BYSE("Byse", emptyList(), hostPrefix = "byse"),
        VOE("Voe", listOf("voe.sx")),
        MP4UPLOAD("MP4Upload", listOf("mp4upload.com")),
        UPNSHARE("UPNShare", listOf("uns.bio")),
        ;

        companion object {
            fun from(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                return entries.firstOrNull { server ->
                    server.hosts.any { host == it || host.endsWith(".$it") } ||
                        server.hostPrefix?.let { host.removePrefix("www.").startsWith(it) } == true
                }
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { it.hosterName.endsWith(server, ignoreCase = true) },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = intl["pref_language_title"],
            summary = "%s",
            entries = listOf(intl["language_sub"], intl["language_dub"]),
            entryValues = listOf("SUB", "DUB"),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = intl["pref_server_title"],
            summary = "%s",
            entries = Server.entries.map { it.label },
            entryValues = Server.entries.map { it.label },
        )
    }

    companion object {
        private val COVER_FALLBACK_REGEX = Regex("""src='([^']+)'""")

        private val DOWNLOAD_SERVERS = setOf(Server.MEGA, Server.TRANSFER)
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "SUB"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "HLS"
    }
}
