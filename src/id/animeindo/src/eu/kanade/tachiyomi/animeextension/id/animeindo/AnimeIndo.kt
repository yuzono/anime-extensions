package eu.kanade.tachiyomi.animeextension.id.animeindo

import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.array
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class AnimeIndo :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(page, params = mapOf("sort" to "view"))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(page, params = mapOf("sort" to "created_at"))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host == baseUrl.toHttpUrl().host) return getAnimeFromUrl(url.pathSegments)

        val params = filters.filterIsInstance<QueryFilter>().associate { it.param to it.value }
        return getListing(page, query, params)
    }

    private suspend fun getAnimeFromUrl(segments: List<String>): AnimesPage {
        val slug = segments.getOrNull(1).orEmpty()
        val path = when (segments.first()) {
            "movie" -> "/movie/$slug"
            "tv-show", "episode" -> "/tv-show/$slug"
            else -> ""
        }
        if (path.isEmpty() || slug.isEmpty()) throw Exception("Unsupported url")
        val anime = getAnimeDetails(SAnime.create().apply { this.url = path })
        return AnimesPage(listOf(anime), false)
    }

    override fun getFilterList(): AnimeFilterList = getAnimeIndoFilters()

    private suspend fun getListing(page: Int, query: String = "", params: Map<String, String>): AnimesPage {
        // The site answers 404 to a slash or a percent sign in the search path
        val search = query.replace(PATH_BREAKING_REGEX, " ").trim()
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (search.isEmpty()) addPathSegment("browse") else addPathSegment("search").addPathSegment(search)
            params.forEach { (name, value) -> if (value.isNotEmpty()) addQueryParameter(name, value) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url).useAsJsoup()
        return AnimesPage(
            animes = document.toAnimeList(),
            hasNextPage = document.selectFirst("button[wire:click^=nextPage]") != null,
        )
    }

    private fun Document.toAnimeList(): List<SAnime> = select("div.relative.group:has(h3)").mapNotNull { card ->
        val link = card.selectFirst("a[href*=/movie/], a[href*=/tv-show/]") ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = card.selectFirst("h3")!!.text()
            thumbnail_url = link.selectFirst("img")?.absUrl("data-src")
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
        val document = getAnimePage(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) getEpisodes(document) else episodes,
        )
    }

    /** Entries saved before the redesign have another path, but may keep their slug. */
    private suspend fun getAnimePage(anime: SAnime): Document {
        if (CURRENT_PATHS.any { anime.url.startsWith(it) }) {
            return client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        }

        val slug = getAnimeUrl(anime).toHttpUrl().pathSegments.last { it.isNotEmpty() }
        CURRENT_PATHS.forEach { path ->
            val response = client.get("$baseUrl$path$slug", CacheControl.FORCE_NETWORK, ensureSuccess = false)
            when {
                response.isSuccessful -> return response.useAsJsoup()
                response.code == 404 -> response.close()
                else -> response.use { throw HttpException(it.code) }
            }
        }
        throw Exception("AnimeIndo sudah berubah. Cari judul ini lagi lalu migrasikan")
    }

    private fun Document.toSAnimeDetails(anime: SAnime) = SAnime.create().apply {
        val heading = selectFirst("h1")!!
        url = anime.url
        title = heading.text()
        thumbnail_url = heading.parent()?.previousElementSibling()?.selectFirst("img")?.absUrl("src") ?: anime.thumbnail_url
        genre = getLinkTexts("genre")
        artist = getLinkTexts("people")
        // The site only tells movies apart
        status = if (isMovie()) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildList {
            heading.nextElementSiblings().firstOrNull { it.normalName() == "p" }?.let { add(it.text()) }
            add(
                listOfNotNull(
                    selectFirst("h2:has(~ h1)")?.text()?.let { "Judul asli: $it" },
                    getLinkTexts("country")?.let { "Negara: $it" },
                    getReleaseDate()?.let { "Rilis: $it" },
                ).joinToString("\n"),
            )
        }.filter(String::isNotEmpty).joinToString("\n\n").ifEmpty { null }
    }

    // The site's language, and so its labels, can be changed in WebView
    private fun Document.getLinkTexts(type: String): String? = select("h1 ~ div a[href*=/$type/]").eachText().joinToString().ifEmpty { null }

    private fun Document.getReleaseDate(): String? = select("h1 ~ div div").firstOrNull { RELEASE_DATE_REGEX.matches(it.ownText()) }?.ownText()

    // Movies have their player on the page itself
    private fun Document.isMovie() = selectFirst(WATCH_SELECTOR) != null

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = getAnimePage(anime).toAnimeList()
        return if (animes.isEmpty()) emptyList() else listOf(Related("Rekomendasi", animes))
    }

    // ============================== Episodes ==============================

    private suspend fun getEpisodes(document: Document): List<SEpisode> {
        if (document.isMovie()) {
            val movie = SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                name = "Movie"
                episode_number = 1F
                date_upload = dateFormat.tryParse(document.getReleaseDate())
            }
            return listOf(movie)
        }

        // The page only holds the first season
        if (document.select(SEASON_SELECTOR).size <= 1) return document.toEpisodeList().reversed()

        return try {
            getSeasonEpisodes(document)
        } catch (e: HttpException) {
            // The page's token expired: another request started a new session in the meantime
            if (e.code != 419) throw e
            getSeasonEpisodes(client.get(document.location(), CacheControl.FORCE_NETWORK).useAsJsoup())
        }.reversed()
    }

    private suspend fun getSeasonEpisodes(document: Document): List<SEpisode> {
        val seasons = document.select(SEASON_SELECTOR)
        val snapshot = document.selectFirst("[wire:snapshot*=season-component]")!!.attr("wire:snapshot")
        val components = seasons.map { season ->
            val id = season.attr("wire:click").substringAfter("'").substringBefore("'")
            LivewireComponentDto(
                snapshot = snapshot,
                updates = emptyMap(),
                calls = listOf(LivewireCallDto(path = "", method = "updateSeason", params = listOf(id))),
            )
        }
        val token = document.selectFirst("meta[name=csrf-token]")!!.attr("content")
        val livewireHeaders = headers.newBuilder().set("X-Livewire", "").build()
        val results = client.post("$baseUrl/livewire/update", livewireHeaders, LivewireRequestDto(token, components).toJsonRequestBody())
            .parseAs<LivewireResponseDto>()
            .components
        check(results.size == seasons.size) { "Tidak semua season dimuat. Coba lagi" }
        return seasons.zip(results).flatMap { (season, result) ->
            Jsoup.parseBodyFragment(result.effects.html, baseUrl).toEpisodeList("${season.text()} - ")
        }
    }

    private fun Document.toEpisodeList(prefix: String = ""): List<SEpisode> = select("div.relative.group:has(h3) > a[href*=/episode/]").map { link ->
        SEpisode.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            // /episode/<slug>/<season>-<episode>
            val number = url.substringAfterLast("-")
            val title = link.parent()!!.selectFirst("h3")!!.text()
            name = buildString {
                append(prefix, "Episode ", number)
                if (title.isNotEmpty() && !UNNAMED_EPISODE_REGEX.matches(title)) append(" - ", title)
            }
            episode_number = number.toFloatOrNull() ?: -1F
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val snapshot = document.selectFirst(WATCH_SELECTOR) ?: return emptyList()
        return snapshot.attr("wire:snapshot").parseAs<WatchSnapshotDto>().data.videos[0].array.mapNotNull { item ->
            val player = item.array[0].parseAs<PlayerDto>()
            val server = Server.fromLabel(player.label) ?: return@mapNotNull null
            Hoster(hosterUrl = player.link, hosterName = server.title)
        }
    }

    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val document = client.get(hoster.hosterUrl).useAsJsoup()
        val player = document.selectFirst("iframe[src], source[src]") ?: return@withContext emptyList()
        val url = player.absUrl("src")
        if (player.normalName() == "source") return@withContext getDirectVideo(url, hoster.hosterName)

        val httpUrl = url.toHttpUrlOrNull() ?: return@withContext emptyList()
        // The site often files a player under another one's label
        val server = Server.fromHost(httpUrl.host) ?: Server.entries.first { it.title == hoster.hosterName }
            // Unknown players that only have a fragment are redirect pages without a stream
            .takeIf { httpUrl.encodedPath != "/" }
        when (server) {
            null, Server.KURAMANIME, Server.ARCHIVE -> emptyList()
            // The site also uses the /embed/<id>!<key> form
            Server.MEGA -> megaExtractor.videosFromUrl(if ('#' in url) url else url.replace('!', '#'))
            Server.BYSE -> filemoonExtractor.videosFromUrl(url, "Byse - ")
            Server.DAILYMOTION -> dailymotionExtractor.videosFromUrl(url)
            Server.DOODSTREAM -> doodExtractor.videosFromUrl(url)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)
            Server.VIDGUARD -> vidGuardExtractor.videosFromUrl(url)
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url)
            Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url)
        }
    }

    /** Many of the site's direct links are dead or play a short Kuramanime logo, so check the file before offering it. */
    private suspend fun getDirectVideo(url: String, name: String): List<Video> {
        val fileName = url.toHttpUrl().pathSegments.last()
        val rangeHeaders = headers.newBuilder().set("Range", "bytes=0-0").build()
        val isAvailable = client.get(url, rangeHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            val size = if (response.code == 206) {
                response.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
            } else {
                response.header("Content-Length")?.toLongOrNull()
            }
            val isFile = response.body.contentType()?.type != "text" && (size == null || size > MAX_LOGO_SIZE)
            response.isSuccessful && (isFile || fileName.endsWith(".m3u8"))
        }
        if (!isAvailable) return emptyList()
        val quality = QUALITY_REGEX.find(fileName)?.value
        return listOf(Video(videoUrl = url, videoTitle = listOfNotNull(name, quality).joinToString(" - "), headers = headers))
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName == server }
                .thenBy { hoster -> Server.entries.indexOfFirst { it.title == hoster.hosterName } },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.value?.dropLast(1)?.toInt() ?: 0 },
        )
    }

    // In the order they are offered. The labels are the site's own names for its players
    private enum class Server(val title: String, private val labels: List<String>, private val hosts: List<String> = emptyList()) {
        KURAMANIME("Kuramanime", listOf("KUMA")),
        ARCHIVE("Archive", listOf("ARC")),
        BYSE("Byse", listOf("FM"), listOf("byse", "filemoon", "sunrong")),
        MEGA("Mega", listOf("MEGA", "MG"), listOf("mega.nz")),
        DAILYMOTION("Dailymotion", listOf("DM"), listOf("dailymotion")),
        DOODSTREAM("DoodStream", listOf("DS"), listOf("dood", "d0o0d", "myvidplay", "playmogo")),
        STREAMWISH("StreamWish", listOf("SW"), listOf("streamwish", "obeywish", "ghbrisk")),
        VIDGUARD("VidGuard", listOf("LS"), listOf("vidguard", "listeamed")),
        VIDHIDE("VidHide", listOf("FL"), listOf("vidhide")),
        STREAMTAPE("Streamtape", listOf("ST"), listOf("streamtape")),
        ;

        companion object {
            fun fromLabel(label: String): Server? = entries.firstOrNull { label in it.labels }

            fun fromHost(host: String): Server? = entries.firstOrNull { server -> server.hosts.any { it in host } }
        }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val servers = Server.entries.map { it.title }
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Server pilihan",
            summary = "%s",
            entries = servers,
            entryValues = servers,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Kualitas pilihan",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    private val dateFormat = SimpleDateFormat("dd MMM, yyyy", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    companion object {
        private val CURRENT_PATHS = listOf("/tv-show/", "/movie/")
        private const val SEASON_SELECTOR = "button[wire:click^=updateSeason]"
        private const val WATCH_SELECTOR = "[wire:snapshot*=watch-component]"

        private val PATH_BREAKING_REGEX = Regex("[/%]+")
        private val RELEASE_DATE_REGEX = Regex("""\d{1,2} \S+, \d{4}""")
        private val UNNAMED_EPISODE_REGEX = Regex("""Episode \d+""")
        private val QUALITY_REGEX = Regex("""\d{3,4}p""")

        // The logo is 3.9 MB, and episodes are over 100 MB
        private const val MAX_LOGO_SIZE = 5_000_000L

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = Server.KURAMANIME.title

        // Set by earlier versions too
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")
    }
}
