package eu.kanade.tachiyomi.animeextension.es.lacartoons

import androidx.preference.PreferenceScreen
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.sendvidextractor.SendvidExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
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
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.Normalizer

@Source
abstract class Lacartoons :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(page, studio = "")

    private suspend fun animesPage(page: Int, studio: String): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (studio.isNotEmpty()) addQueryParameter("Categoria_id", studio)
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url).useAsJsoup()
        val hasNextPage = document.selectFirst(".pagination a[rel=next]") != null
        return AnimesPage(document.animeList(), hasNextPage)
    }

    private fun Document.animeList() = select(".conjuntos-series a[href]").map(::animeFromElement)

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.selectFirst(".nombre-serie")!!.text()
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val text = query.trim().replace(SPACES_REGEX, " ")
        if (text.isEmpty()) return animesPage(page, filters.firstInstanceOrNull<StudioFilter>()?.value.orEmpty())

        // The site drops the accents of the query but not those of the titles, so "Capitán" never matches.
        // Its search is an SQL LIKE, where `_` stands for any letter: the results are then checked here.
        // It fails when a pattern is so broad that it matches a broken entry, hence the narrower retry.
        val broad = searchTitles(text.replaceLetters { it.unaccented() in ACCENTED_LETTERS })
        val response = if (broad.isSuccessful) {
            broad
        } else {
            broad.close()
            searchTitles(text.replaceLetters { it != it.unaccented() }, ensureSuccess = true)
        }

        val key = text.searchKey()
        // Results come in a single page
        return AnimesPage(response.useAsJsoup().animeList().filter { key in it.title.searchKey() }, false)
    }

    private suspend fun searchTitles(title: String, ensureSuccess: Boolean = false): Response {
        val url = baseUrl.toHttpUrl().newBuilder().addQueryParameter("Titulo", title).build()
        return client.get(url, ensureSuccess = ensureSuccess)
    }

    private inline fun String.replaceLetters(predicate: (Char) -> Boolean) = map { if (predicate(it)) '_' else it }.joinToString("")

    private fun Char.unaccented(): Char = Normalizer.normalize(toString(), Normalizer.Form.NFD).first()

    private fun String.searchKey() = map { it.unaccented() }.joinToString("").lowercase()

    override fun getFilterList(): AnimeFilterList = getFilters()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val heading = document.selectFirst("h2.subtitulo-serie-seccion")!!
        title = heading.ownText()
        // The studio's class differs per studio, and the recommended series have one too
        val studio = heading.selectFirst(".marcador")?.text()?.takeIf(String::isNotEmpty)
        author = studio
        genre = studio
        thumbnail_url = document.selectFirst(".imagen-serie img")?.absUrl("src")
        status = SAnime.COMPLETED
        description = buildString {
            // Series without a synopsis have an "x" instead
            document.infoValue("Reseña")?.takeIf { it.length > 1 }?.let(::append)
            val info = listOf("Año", "Idioma", "Valoración").mapNotNull { label ->
                document.infoValue(label)?.let { "$label: $it" }
            }
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString("\n"))
            }
        }.takeIf(String::isNotEmpty)
    }

    private fun Document.infoValue(label: String): String? = select(".informacion-serie-seccion > p")
        .firstOrNull { it.ownText().startsWith(label) }
        ?.selectFirst("span")
        ?.text()
        ?.takeIf(String::isNotEmpty)

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(getAnimeUrl(anime)).useAsJsoup()
            .select(".series-recomendadas > a[href]")
            .map(::animeFromElement)
        return if (animes.isEmpty()) emptyList() else listOf(Related("Series recomendadas", animes))
    }

    // ============================== Episodes ==============================

    // Each season heading is followed by the panel with its episodes
    private fun episodeListParse(document: Document): List<SEpisode> = document.select(".estilo-temporada")
        .zip(document.select(".episodio-panel"))
        .flatMap { (heading, panel) ->
            val season = heading.ownText().filter(Char::isDigit)
            panel.select("ul > li > a[href]").map { season to it }
        }
        .mapIndexed { index, (season, element) ->
            val number = element.selectFirst("span")?.text().orEmpty().filter(Char::isDigit)
            SEpisode.create().apply {
                setUrlWithoutDomain(element.absUrl("href"))
                name = "T$season - E$number - ${element.ownText()}"
                // Counted across the seasons
                episode_number = (index + 1).toFloat()
            }
        }
        .reversed()

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        .select("iframe[src]")
        .mapNotNull { iframe ->
            // Some have leftovers of an attribute after the url: `https://ok.ru/videoembed/1" XSSMARK="1`
            val url = iframe.attr("src").substringBefore('"').trim().toHttpUrlOrNull()
            val host = url?.let(Host::find) ?: return@mapNotNull null
            Hoster(hosterUrl = url.toString(), hosterName = host.label)
        }

    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val sendvidExtractor by lazy { SendvidExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }

    private val dashInterceptor = DashInterceptor()
    override val streamInterceptors: List<StreamInterceptor> = listOf(dashInterceptor)

    // Most extractors make blocking calls
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl.toHttpUrl()
        when (Host.find(url)) {
            Host.OKRU -> okruExtractor.videosFromUrl(hoster.hosterUrl)
            Host.RPMVID -> rpmvidVideoList(url)
            Host.SENDVID -> sendvidExtractor.videosFromUrl(hoster.hosterUrl)
            Host.VIDHIDE -> vidHideVideoList(url)
            // Deleted files have the relative url of a placeholder
            Host.YOURUPLOAD -> yourUploadExtractor.videoFromUrl(hoster.hosterUrl, headers)
                .filter { it.videoUrl.startsWith("http") }
            null -> emptyList()
        }
    }

    // The copy on the host's own domain has dead segments, and one without a quality is an error page
    private suspend fun vidHideVideoList(url: HttpUrl): List<Video> = vidHideExtractor
        .videosFromUrl("$VIDHIDE_URL/v/${url.pathSegments.last()}")
        .filter { !it.videoUrl.startsWith(VIDHIDE_URL) && it.quality() > 0 }

    /** The player only looks up where the file is now, which is a VidHide-like host. */
    private suspend fun rpmvidVideoList(url: HttpUrl): List<Video> {
        val id = url.fragment?.substringBefore('&')?.takeIf(String::isNotEmpty) ?: return emptyList()
        val resolveUrl = url.newBuilder()
            .encodedPath("/api/public/resolve")
            .fragment(null)
            .addQueryParameter("file1", id)
            .addQueryParameter("host", url.host)
            .build()
        // Deleted files answer 404, without a url
        val playerUrl = client.get(resolveUrl, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .parseAs<ResolveDto>().url ?: return emptyList()
        val videos = vidHideExtractor.videosFromUrl(playerUrl) { "${Host.RPMVID.label} - ${it.removeSuffix(" (hls)")}" }
        return videos.map { video ->
            // Only playlists have a quality, not direct files
            if (video.quality() == 0) return@map video
            // The player starts with the first audio track, and the site is in Spanish
            val audioTracks = video.audioTracks.sortedByDescending { SPANISH_REGEX.containsMatchIn(it.lang) }
            dashInterceptor.toDash(video.copy(audioTracks = audioTracks), referer = playerUrl)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return sortedWith(
            compareByDescending<Video> { it.quality() == quality }.thenByDescending { it.quality() },
        )
    }

    private fun Video.quality(): Int = QUALITY_REGEX.find(videoTitle)?.groupValues?.get(1)?.toInt() ?: 0

    @Serializable
    private class ResolveDto(val url: String? = null)

    private enum class Host(val label: String, private val domain: String) {
        OKRU("Okru", "ok.ru"),
        RPMVID("Rpmvid", "rpmvid.com"),
        SENDVID("Sendvid", "sendvid.com"),
        VIDHIDE("VidHide", "dhtpre.com"),
        YOURUPLOAD("YourUpload", "yourupload.com"),
        ;

        companion object {
            fun find(url: HttpUrl): Host? = entries.firstOrNull { url.host == it.domain || url.host.endsWith(".${it.domain}") }
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        // dhtpre.com, which the site links to, no longer serves its files; this domain of the same host does
        private const val VIDHIDE_URL = "https://callistanise.com"

        private const val ACCENTED_LETTERS = "aeiounAEIOUN"
        private val SPACES_REGEX = Regex("""\s+""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val SPANISH_REGEX = Regex("""espa|spanish|latin|castellano""", RegexOption.IGNORE_CASE)

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")
    }
}
