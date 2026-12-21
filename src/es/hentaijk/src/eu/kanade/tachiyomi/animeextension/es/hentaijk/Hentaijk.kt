package eu.kanade.tachiyomi.animeextension.es.hentaijk

import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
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
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.decodeBase64
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Hentaijk :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override val streamInterceptors = listOf(TenguStream)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(directoryUrl(page).addQueryParameter("filtro", "popularidad").build())

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = animesPage(directoryUrl(page).build())

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // The site answers 404 to an encoded slash
        val text = query.replace('/', ' ').trim()
        if (text.isEmpty()) return animesPage(directoryUrl(page).addFilters(filters).build())

        // Search results come in a single page
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("buscar")
            .addPathSegment(text)
            .build()
        return animesPage(url)
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private fun directoryUrl(page: Int): HttpUrl.Builder = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment("directorio")
        .addQueryParameter("p", page.toString())

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("a.dir-card").map(::animeFromElement)
        val hasNextPage = document.selectFirst(".dir-pagination a[rel=next]") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.selectFirst(".dir-card-title")!!.text()
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    // =========================== Anime Details ============================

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
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1.anid-title")!!.text()
        thumbnail_url = document.selectFirst(".anime_pic img")?.absUrl("src")
        genre = document.select(".anid-genres-wrap a").joinToString { it.text() }.takeIf(String::isNotEmpty)
        author = document.metaValue("Estudio")
        status = parseStatus(document.selectFirst(".anid-status-pill")?.text())
        description = buildString {
            document.selectFirst("p.anid-synopsis")?.text()?.takeIf(String::isNotEmpty)?.let(::append)
            val info = listOf("Tipo", "Temporada", "Emitido", "Duración").mapNotNull { label ->
                document.metaValue(label)?.let { "$label: $it" }
            }
            val altTitles = document.select(".anid-alt-item").mapNotNull { item ->
                val name = item.selectFirst("span")?.text()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                item.selectFirst("b")?.text()?.takeIf(String::isNotEmpty)?.let { "$it: $name" } ?: name
            }
            listOf(info, altTitles).filter { it.isNotEmpty() }.forEach { lines ->
                if (isNotEmpty()) append("\n\n")
                append(lines.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
        initialized = true
    }

    private fun Document.metaValue(label: String): String? = select("ul.anid-meta-list > li")
        .firstOrNull { it.selectFirst("> span")?.text() == label }
        ?.selectFirst("> strong")
        ?.text()
        ?.takeIf(String::isNotEmpty)

    private fun parseStatus(status: String?): Int {
        val lowercase = status?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "emision" in lowercase || "emisión" in lowercase || "estrenar" in lowercase -> SAnime.ONGOING
            "concluido" in lowercase || "finalizado" in lowercase -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(document: Document, anime: SAnime): List<SEpisode> {
        val animeId = document.selectFirst("#guardar-anime[data-anime]")!!.attr("data-anime")
        val token = document.selectFirst("meta[name=csrf-token]")!!.attr("content")
        val body = FormBody.Builder().add("_token", token).build()
        val episodeHeaders = headersBuilder()
            .set("Referer", getAnimeUrl(anime))
            .set("X-Requested-With", "XMLHttpRequest")
            .build()

        val episodes = mutableListOf<SEpisode>()
        var page = 1
        do {
            val episodesPage = client.post("$baseUrl/ajax/episodes/$animeId/$page", episodeHeaders, body)
                .parseAs<EpisodesPageDto>()
            episodesPage.data.mapTo(episodes) { it.toSEpisode(anime.url) }
            page++
        } while (episodesPage.currentPage < episodesPage.lastPage && episodesPage.data.isNotEmpty())

        return episodes.sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val script = document.selectFirst("script:containsData(var video = [])")?.data() ?: return emptyList()

        // The site's own players, as iframes in `video[<id>]`, named by their buttons
        val players = PLAYER_REGEX.findAll(script).associate { it.groupValues[1] to it.groupValues[2] }
        val playerHosters = document.select(".bg-servers a.servers[data-id]").mapNotNull { button ->
            val url = players[button.attr("data-id")]?.let { document.location().toHttpUrl().resolve(it) } ?: return@mapNotNull null
            Hoster(
                hosterUrl = url.toString(),
                hosterName = button.text().ifEmpty { return@mapNotNull null } + languageSuffix(button.langClass()),
                internalData = PLAYER,
            )
        }

        // The external hosts, which the page adds to the same list
        val serverHosters = SERVERS_REGEX.find(script)?.groupValues?.get(1)
            ?.parseAs<List<ServerDto>>()
            .orEmpty()
            .mapNotNull { server ->
                val url = server.remote.decodeBase64()?.utf8()?.trim()?.takeIf { it.toHttpUrlOrNull() != null } ?: return@mapNotNull null
                val host = Host.find(server.server, url) ?: return@mapNotNull null
                Hoster(
                    hosterUrl = url,
                    hosterName = host.label + languageSuffix(server.lang),
                    internalData = host.name,
                )
            }

        // Only the preferred few load before the player opens
        return (playerHosters + serverHosters).sortHosters().mapIndexed { index, hoster ->
            Hoster(
                hosterUrl = hoster.hosterUrl,
                hosterName = hoster.hosterName,
                internalData = if (index == 0 && hoster.internalData == PLAYER) FIRST_PLAYER else hoster.internalData,
                lazy = index >= EAGER_HOSTERS,
            )
        }
    }

    private fun Element.langClass(): Int? = classNames().firstOrNull { it.startsWith("lg_") }?.removePrefix("lg_")?.toIntOrNull()

    private fun languageSuffix(lang: Int?) = if (lang == LANG_LATINO) LATINO_SUFFIX else ""

    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (hoster.internalData == PLAYER || hoster.internalData == FIRST_PLAYER) {
            // Its stream url expires, so it is read from the player page when played. Anikku only
            // auto-plays such a video when it is preferred, so the first hoster's is.
            val video = Video(videoTitle = hoster.hosterName, internalData = url, preferred = hoster.internalData == FIRST_PLAYER)
            return listOf(video)
        }
        val host = Host.entries.firstOrNull { it.name == hoster.internalData } ?: return emptyList()
        val lang = if (hoster.hosterName.endsWith(LATINO_SUFFIX)) LATINO_SUFFIX.trim() else ""
        val prefix = lang.takeIf(String::isNotEmpty)?.let { "$it " }.orEmpty()
        return when (host) {
            Host.OKRU -> okruExtractor.videosFromUrl(url, lang)
            Host.STREAMWISH -> streamWishExtractor.videosFromUrl(url) { "${prefix}StreamWish - $it" }
            Host.MEGA -> megaExtractor.videosFromUrl(url, prefix)
            else -> withContext(Dispatchers.IO) { blockingVideoList(host, url, lang, prefix) }
        }
    }

    private fun blockingVideoList(host: Host, url: String, lang: String, prefix: String): List<Video> = when (host) {
        Host.VOE -> voeExtractor.videosFromUrl(url, lang)
        Host.FILEMOON -> filemoonExtractor.videosFromUrl(url, "${prefix}Filemoon - ", headers)
        Host.MIXDROP -> mixDropExtractor.videosFromUrl(url, prefix = prefix)
        Host.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers, prefix)
        Host.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url, "${prefix}Streamtape")
        Host.OKRU, Host.STREAMWISH, Host.MEGA -> emptyList()
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        val playerUrl = video.internalData.takeIf(String::isNotEmpty) ?: return video
        val page = client.get(playerUrl, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val streamUrl = STREAM_REGEX.find(page)?.groupValues?.get(1) ?: return null
        return video.copy(videoUrl = streamUrl, headers = headers, initialized = true)
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.startsWith(server, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    /** An external host of the episode page, found by its name or url. */
    private enum class Host(val label: String, private val hosts: List<String>) {
        OKRU("Okru", listOf("ok.ru", "okru")),
        STREAMWISH("StreamWish", listOf("streamwish", "hgcloud", "wish")),
        VOE("VOE", listOf("voe")),
        FILEMOON("Filemoon", listOf("filemoon", "bysekoze")),
        MIXDROP("Mixdrop", listOf("mixdrop", "mxdrop")),
        MP4UPLOAD("Mp4Upload", listOf("mp4upload")),
        STREAMTAPE("Streamtape", listOf("streamtape")),
        MEGA("Mega", listOf("mega.nz", "mega")),
        ;

        companion object {
            fun find(name: String, url: String): Host? {
                val lowercase = name.lowercase()
                val urlHost = url.toHttpUrlOrNull()?.host.orEmpty()
                return entries.firstOrNull { host -> host.hosts.any { it in lowercase } }
                    ?: entries.firstOrNull { host -> host.hosts.any { it in urlHost } }
            }
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val PLAYER = "player"
        private const val FIRST_PLAYER = "first_player"
        private const val LANG_LATINO = 3
        private const val LATINO_SUFFIX = " [LAT]"
        private const val EAGER_HOSTERS = 3

        private val PLAYER_REGEX = Regex("""video\[(\d+)\]\s*=\s*'<iframe[^>]*?\ssrc="([^"]+)"""")
        private val SERVERS_REGEX = Regex("""var servers\s*=\s*(\[.*?\]);""")
        private val STREAM_REGEX = Regex("""['"](https?://[^'"\s]+\.(?:m3u8|mp4)(?:\?[^'"\s]*)?)['"]""")

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Sabrosio"
        private val SERVERS = listOf("Sabrosio", "Magi", "Tengu") + Host.entries.map { it.label }

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")
    }
}
