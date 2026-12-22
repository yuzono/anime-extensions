package eu.kanade.tachiyomi.animeextension.es.mundodonghua

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.autoUnpacker
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class MundoDonghua :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy { migrateOldQuality() }

    // The player API answers with an empty body without it
    override fun headersBuilder() = super.headersBuilder().set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(listUrl("lista-donghuas", page))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(listUrl("lista-episodios", page)).useAsJsoup()
        val animes = document.select(CARD_SELECTOR).map { card ->
            card.toSAnime().apply {
                // From the episode, /ver/<slug>/<number>, to its series
                url = "/donghua/" + url.removePrefix("/ver/").substringBefore('/')
                title = title.substringBeforeLast(" Episodio ")
            }
        }
        return AnimesPage(animes.distinctBy { it.url }, document.hasNextPage())
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // An encoded slash would end the search term
        val text = query.replace('/', ' ').trim()
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.genre
        val list = filters.firstInstanceOrNull<ListFilter>()?.path ?: "lista-donghuas"

        return animesPage(
            when {
                text.isNotEmpty() -> siteUrl("busquedas", text)
                genre != null -> siteUrl("genero", genre)
                else -> listUrl(list, page)
            },
        )
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
        ListFilter(),
        AnimeFilter.Separator(),
        AnimeFilter.Header("El género ignora la lista"),
        GenreFilter(),
    )

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        return AnimesPage(document.select(CARD_SELECTOR).map { it.toSAnime() }, document.hasNextPage())
    }

    private fun siteUrl(vararg segments: String): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .apply { segments.forEach { addPathSegment(it) } }
        .build()

    private fun listUrl(list: String, page: Int) = siteUrl(list, page.toString())

    private fun Element.toSAnime() = SAnime.create().apply {
        setUrlWithoutDomain(absUrl("href"))
        title = selectFirst(".md-card-title")!!.text()
        thumbnail_url = selectFirst("div.md-card-img img")?.absUrl("src")
    }

    private fun Document.hasNextPage() = selectFirst("nav.md-pagination a:has(i.fa-chevron-right)") != null

    // ========================= Details & Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    private fun detailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1.md-detail-title")!!.text()
        thumbnail_url = document.selectFirst("div.md-detail-poster img")?.absUrl("src")
        description = document.selectFirst("p.md-detail-synopsis")?.text()
        genre = document.select("div.md-genres-block a.md-genre-tag").joinToString { it.text() }
        status = parseStatus(document.selectFirst("span.md-emision-badge")?.text().orEmpty().lowercase())
    }

    private fun parseStatus(status: String): Int = when {
        "en emisión" in status -> SAnime.ONGOING
        "finalizada" in status -> SAnime.COMPLETED
        "cancelada" in status -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    private fun episodesParse(document: Document): List<SEpisode> = document
        .select("ul.md-episode-list li.md-episode-item a.md-ep-link")
        .map { element ->
            SEpisode.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                val number = url.trimEnd('/').substringAfterLast('/')
                name = "Episodio $number"
                episode_number = number.toFloatOrNull() ?: 0f
            }
        }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = client.get(getAnimeUrl(anime)).useAsJsoup()
        .select("div.md-related-list a.md-related-item")
        .groupBy({ it.selectFirst(".md-related-type")?.text().orEmpty() }) { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                title = element.selectFirst(".md-related-title")!!.text()
                thumbnail_url = element.selectFirst("img.md-related-thumb")?.absUrl("src")
            }
        }
        .map { (type, animes) -> Related(type, animes) }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val scripts = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
            .select("script")
            .map { it.data() }
            .filter { "eval(function(p,a,c,k,e" in it }
            .mapNotNull(::autoUnpacker)
            .joinToString("\n")

        val embeds = PLAYER_REGEX.findAll(scripts).associate { it.groupValues[1] to it.groupValues[2] }
        val dmproSlug = DMPRO_SLUG_REGEX.find(scripts)?.groupValues?.get(1)

        val hosters = Server.entries.mapNotNull { server ->
            val url = when (server) {
                Server.DMPRO -> dmproSlug?.let {
                    siteUrl("api_donghua.php").newBuilder().addQueryParameter("slug", it).build().toString()
                }
                else -> embeds[server.tab]
            } ?: return@mapNotNull null
            server to url
        }

        // Only the preferred few load before the player opens
        return hosters.sortedByDescending { (server) -> server.label == preferredServer }
            .mapIndexed { index, (server, url) ->
                Hoster(
                    hosterUrl = url,
                    hosterName = server.label,
                    internalData = server.name,
                    lazy = index >= EAGER_HOSTERS,
                )
            }
    }

    // =============================== Videos ===============================

    private val trackClient by lazy { client.newBuilder().addInterceptor(TrackInterceptor).build() }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }

    // Most of the extractors make blocking calls
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.valueOf(hoster.internalData)) {
            Server.DMPRO -> dmproVideos(url)
            // Byse only plays from its embed page
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.replace("/d/", "/e/"), headers = headers)
            Server.VOE -> voeExtractor.videosFromUrl(url)
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)
        }
    }

    /** The site's own player, which proxies Dailymotion's playlists. */
    private suspend fun dmproVideos(apiUrl: String): List<Video> {
        val player = client.get(apiUrl, CacheControl.FORCE_NETWORK).parseAs<List<PlayerDto>>().lastOrNull()
            ?: return emptyList()
        val page = client.get(siteUrl("dmplayer", player.url), CacheControl.FORCE_NETWORK).bodyString()
        val manifest = MANIFEST_REGEX.find(page)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: return emptyList()

        return playlistUtils.extractFromHls(
            playlistUrl = baseUrl.toHttpUrl().resolve(manifest)!!.toString(),
            referer = "$baseUrl/",
            videoNameGen = { "${Server.DMPRO.label} - $it" },
        ).map {
            // The subtitles are burnt in, and the tracks are Dailymotion's automatic transcripts
            it.copy(subtitleTracks = emptyList(), internalData = Server.DMPRO.name)
        }
    }

    /** The app's FFmpeg can't resume fMP4 HLS after a seek, so Dmpro's newer videos are played as DASH. */
    override suspend fun fetchResolvedVideo(video: Video): Video? {
        if (video.initialized || video.internalData != Server.DMPRO.name) return video
        val videoHeaders = video.headers ?: headers
        val playlist = client.get(video.videoUrl, videoHeaders).bodyString()
        // The proxy's error page is listed as a video too
        if (!playlist.startsWith("#EXTM3U")) return null
        if ("#EXT-X-MAP:" !in playlist) return video.copy(initialized = true)
        val url = video.videoUrl
        val audioUrl = video.audioTracks.firstOrNull()?.url
        return video.copy(
            videoUrl = if (audioUrl != null) {
                HlsDashServer.register(client, videoHeaders, url, audioUrl)
            } else {
                HlsDashServer.register(trackClient, videoHeaders, "$url#${TrackInterceptor.VIDEO}", "$url#${TrackInterceptor.AUDIO}")
            },
            audioTracks = emptyList(),
            initialized = true,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferred = preferredQuality.toInt()
        fun Video.quality() = QUALITY_REGEX.find(videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return sortedWith(
            compareByDescending<Video> { it.quality() == preferred }.thenByDescending { it.quality() },
        )
    }

    // ============================ Preferences =============================

    private val preferredServer get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
    private val preferredQuality get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    /** The quality setting used to hold both, as in "Filemoon:1080p", or "VoeCDN" by default. */
    private fun SharedPreferences.migrateOldQuality() {
        val old = getString(PREF_QUALITY_KEY, null) ?: return
        if (old in QUALITIES) return
        val quality = old.substringAfter(':').removeSuffix("p")
        edit().apply {
            putString(PREF_QUALITY_KEY, quality.takeIf { it in QUALITIES } ?: PREF_QUALITY_DEFAULT)
            SERVERS.firstOrNull { old.startsWith("$it:") }?.let { putString(PREF_SERVER_KEY, it) }
        }.apply()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // The settings can be opened before anything else reads them
        preferences.migrateOldQuality()
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val CARD_SELECTOR = "div.md-card-grid > div.md-card > a"

        private const val EAGER_HOSTERS = 3

        private const val PREF_SERVER_KEY = "preferred_server"
        private val SERVERS = Server.entries.map { it.label }
        private val PREF_SERVER_DEFAULT = Server.DMPRO.label

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")

        // $("#fmoon_play").append("<iframe src=\'https://...\' ...
        private val PLAYER_REGEX = Regex("""#(\w+)_play"\)\.append\("<iframe src=\\?'([^'\\]+)""")
        private val DMPRO_SLUG_REGEX = Regex(""""slug":"([^"]+)"""")
        private val MANIFEST_REGEX = Regex("""manifest:\s*"([^"]+)"""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")
    }
}
