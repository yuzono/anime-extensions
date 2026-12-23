package eu.kanade.tachiyomi.animeextension.es.cinecalidad

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.goodstramextractor.GoodStreamExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.es.cinecalidad.extractors.VimeosExtractor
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar

@Source
abstract class CineCalidad :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override val streamInterceptors = listOf(VimeosExtractor.VimeosStream)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(listingUrl(null, page))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = animesPage(releasesUrl(page))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = listingUrl(null, page).newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
            return animesPage(url)
        }

        return when (val category = filters.firstInstanceOrNull<CategoryFilter>()?.category) {
            null -> getPopularAnime(page)
            is Category.Listing -> animesPage(listingUrl(category.path, page))
            Category.Releases -> getLatestUpdates(page)
            Category.Featured -> featuredAnimes()
        }
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private fun listingUrl(path: String?, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        path?.let(::addPathSegments)
        if (page > 1) addPathSegments("page/$page")
        addPathSegment("")
    }.build()

    private fun releasesUrl(page: Int): HttpUrl {
        val year = Calendar.getInstance().get(Calendar.YEAR)
        return listingUrl("fecha-de-lanzamiento/$year", page)
    }

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("article.item[data-cf] .custom").mapNotNull(::animeFromElement)
        val hasNextPage = document.selectFirst(".nextpostslink") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst("a[href]") ?: return null
        val img = element.selectFirst("img")
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = img?.attr("alt")?.takeIf(String::isNotBlank)
                ?: element.selectFirst(".in_title")?.text()
                ?: return null
            thumbnail_url = img?.imageUrl()
        }
    }

    private suspend fun featuredAnimes(): AnimesPage {
        val document = client.get(listingUrl(null, 1)).useAsJsoup()
        val animes = document.select(".destacados-widget a[href]").map { link ->
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.attr("title")
                thumbnail_url = link.selectFirst("img")?.imageUrl()
            }
        }.filter { it.title.isNotBlank() }
        return AnimesPage(animes, false)
    }

    // Lazy images keep a placeholder data uri in src and the real one in data-src.
    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }
        .takeIf { it.startsWith("http") }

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
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst(".single_left h1")?.text()?.takeIf(String::isNotEmpty) ?: anime.title
        thumbnail_url = document.selectFirst(".single_left table img")?.imageUrl() ?: anime.thumbnail_url
        description = document.select(".single_left table p").text()
            .substringBefore("Títulos:")
            .removeSurrounding("\"")
            .trim()
            .takeIf(String::isNotEmpty)
        genre = document.info("Género")
        author = document.info("Director") ?: document.info("Creador")
        artist = document.info("Elenco")?.substringBefore(",")
        if (anime.isMovie()) {
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        } else {
            status = SAnime.UNKNOWN
        }
        initialized = true
    }

    private fun Document.info(label: String): String? = select(".single_left span:has(> strong)")
        .map { it.text() }
        .firstOrNull { it.startsWith("$label:") }
        ?.substringAfter(":")
        ?.trim()
        ?.takeIf(String::isNotEmpty)

    private fun SAnime.isMovie() = url.contains("/ver-pelicula/")

    // ============================== Episodes ==============================

    private fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        if (anime.isMovie()) {
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(document.location())
                    name = "Película"
                    episode_number = 1F
                },
            )
        }

        return document.select("ul.episodios li").mapIndexedNotNull { index, element ->
            val link = element.selectFirst(".episodiotitle a[href]") ?: return@mapIndexedNotNull null
            val numbering = element.selectFirst(".numerando")?.text().orEmpty()
            SEpisode.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                name = EPISODE_REGEX.matchEntire(numbering)?.destructured
                    ?.let { (season, episode) -> "T$season - E$episode - ${link.text()}" }
                    ?: "$numbering ${link.text()}".trim()
                episode_number = (index + 1).toFloat()
            }
        }.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        return document.select("#playeroptionsul li[data-option]")
            .filterNot { it.hasClass("dooplay_player_option_trailer") }
            .mapNotNull { option ->
                val url = option.attr("data-option").takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                Hoster(
                    hosterUrl = url,
                    hosterName = option.ownText().ifEmpty { url.toHttpUrl().host },
                )
            }
    }

    private val vimeosExtractor by lazy { VimeosExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamWishExtractor by lazy {
        val streamWishHeaders = headers.newBuilder()
            .set("Origin", "https://streamwish.to")
            .set("Referer", "https://streamwish.to/")
            .build()
        StreamWishExtractor(client, streamWishHeaders)
    }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamlareExtractor by lazy { StreamlareExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val burstCloudExtractor by lazy { BurstCloudExtractor(client) }
    private val fastreamExtractor by lazy { FastreamExtractor(client, headers) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val goodStreamExtractor by lazy { GoodStreamExtractor(client, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val vudeoExtractor by lazy { VudeoExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val name = hoster.hosterName
        val host = url.toHttpUrl().host.lowercase()
        when {
            "vimeos" in host -> vimeosExtractor.videosFromUrl(url, referer = "$baseUrl/", prefix = name)

            "voe" in host -> voeExtractor.videosFromUrl(url, prefix = "$name:")

            "ok.ru" in host || "okru" in host -> okruExtractor.videosFromUrl(url, prefix = "$name:")

            "filemoon" in host || "moonplayer" in host -> {
                val origin = "https://${url.toHttpUrl().host}"
                val filemoonHeaders = headers.newBuilder()
                    .set("Origin", origin)
                    .set("Referer", "$origin/")
                    .build()
                filemoonExtractor.videosFromUrl(url, prefix = "$name:", headers = filemoonHeaders)
            }

            "uqload" in host -> uqloadExtractor.videosFromUrl(url)

            "mp4upload" in host -> mp4uploadExtractor.videosFromUrl(url, headers)

            "wish" in host -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "$name:$it" })

            "dood" in host || "ds2play" in host ->
                doodExtractor.videosFromUrl(url.replace("https://doodstream.com/e/", "https://dood.to/e/"), name)

            "streamlare" in host -> streamlareExtractor.videosFromUrl(url)

            "yourupload" in host -> yourUploadExtractor.videoFromUrl(url, headers = headers)

            "burst" in host -> burstCloudExtractor.videoFromUrl(url, headers = headers)

            "fastream" in host -> fastreamExtractor.videosFromUrl(url, prefix = "$name:")

            "upstream" in host -> upstreamExtractor.videosFromUrl(url)

            "streamtape" in host || "stape" in host -> streamTapeExtractor.videosFromUrl(url, quality = name)

            "mixdrop" in host -> mixDropExtractor.videosFromUrl(url, prefix = "$name:")

            "vudeo" in host -> vudeoExtractor.videosFromUrl(url)

            listOf("vidhide", "streamhide", "guccihide", "streamvid", "ahvsh").any { it in host } ->
                vidHideExtractor.videosFromUrl(url)

            "goodstream" in host -> goodStreamExtractor.videosFromUrl(url, name = "$name: ")

            else -> universalExtractor.videosFromUrl(url, headers, prefix = name)
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(server, true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Preferences =============================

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
        private val EPISODE_REGEX = Regex("""^S(\d+)-E(\d+)$""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Vimeos"
        private val SERVER_LIST = arrayOf(
            "Vimeos", "Videoapp", "Voe", "Filemoon", "StreamWish", "Doodstream", "Okru",
            "Mp4Upload", "YourUpload", "BurstCloud", "Upstream", "StreamTape", "Fastream", "Streamlare",
        )
    }
}
