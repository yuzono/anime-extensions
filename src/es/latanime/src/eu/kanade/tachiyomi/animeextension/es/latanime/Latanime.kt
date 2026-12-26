package eu.kanade.tachiyomi.animeextension.es.latanime

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Latanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/animes?p=$page", headers)
        .use { it.asJsoup().toAnimesPage() }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        // The home page feed is a single block with no pagination
        if (page > 1) return AnimesPage(emptyList(), false)
        val document = client.get(baseUrl, headers).use { it.asJsoup() }
        val animes = document.select(LATEST_SELECTOR).mapNotNull { element ->
            val episodeUrl = element.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            val segments = episodeUrl.pathSegments
            if (segments.firstOrNull() != "ver") return@mapNotNull null
            val slug = segments.getOrNull(1)
                ?.let { EPISODE_SUFFIX_REGEX.replace(it, "") }
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val heading = element.selectFirst(LATEST_TITLE_SELECTOR)?.text()
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val animeTitle = EPISODE_PREFIX_REGEX.replace(heading, "")
                .takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SAnime.create().apply {
                url = "/anime/$slug"
                title = animeTitle
                thumbnail_url = element.imageUrl()
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$baseUrl/buscar".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("p", page.toString())
                .build()
        } else {
            "$baseUrl/animes".toHttpUrl().newBuilder().apply {
                Filters.getQueryParameters(filters).forEach { (key, value) -> addQueryParameter(key, value) }
                addQueryParameter("p", page.toString())
            }.build()
        }
        return client.get(url, headers).use { it.asJsoup().toAnimesPage() }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}", headers).use { it.asJsoup() }

        val newEpisodes = if (fetchEpisodes) parseEpisodes(document) else episodes
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = newEpisodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst(DETAIL_TITLE_SELECTOR)?.text()
            ?.takeIf { it.isNotEmpty() } ?: anime.title
        thumbnail_url = anime.thumbnail_url
        description = buildString {
            document.selectFirst(DETAIL_DESCRIPTION_SELECTOR)?.text()
                ?.takeIf { it.isNotEmpty() }?.let { append(it) }
            document.selectFirst(DETAIL_ALT_TITLE_SELECTOR)?.text()
                ?.takeIf { it.isNotEmpty() }?.let {
                    if (isNotEmpty()) append("\n\n")
                    append(it)
                }
        }.takeIf { it.isNotEmpty() } ?: anime.description
        genre = document.select(DETAIL_GENRE_SELECTOR).joinToString { it.text() }
            .takeIf { it.isNotEmpty() } ?: anime.genre
        status = parseStatus(document.selectFirst(DETAIL_STATUS_SELECTOR))
            .takeIf { it != SAnime.UNKNOWN } ?: anime.status
        initialized = true
    }

    private fun parseEpisodes(document: Document): List<SEpisode> {
        val elements = document.select(EPISODE_SELECTOR)
        if (elements.isEmpty()) {
            // Pre-release entries render the chapter heading with no episodes yet
            if (document.selectFirst(EPISODE_HEADING_SELECTOR) != null) return emptyList()
            throw Exception("Could not find the episode list. Check if there are any in WebView.")
        }
        return elements.mapNotNull { element ->
            val path = element.absUrl("href").toHttpUrlOrNull()?.encodedPath ?: return@mapNotNull null
            val episodeName = element.text().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val number = EPISODE_TITLE_REGEX.find(episodeName)?.groupValues?.get(1)
                ?: EPISODE_SUFFIX_REGEX.find(path)?.groupValues?.get(1)
            val episodeNumber = number?.toFloatOrNull() ?: return@mapNotNull null
            SEpisode.create().apply {
                setUrlWithoutDomain(path)
                name = episodeName
                episode_number = episodeNumber
            }
        }.distinctBy { it.url }.sortedByDescending { it.episode_number }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get("$baseUrl${episode.url}", headers).use { it.asJsoup() }
        return document.select(SERVER_SELECTOR).mapNotNull { element ->
            val encoded = element.attr("data-player").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val embed = embedUrl(encoded) ?: return@mapNotNull null
            Hoster(hosterUrl = embed, hosterName = serverLabel(embed.toHttpUrl().host))
        }.distinctBy { it.hosterUrl }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        // Ignore a blank value stored by an earlier build
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
            .ifEmpty { PREF_SERVER_DEFAULT }
        return sortedByDescending { it.hosterName == server }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val prefix = "${hoster.hosterName} - "
        // The site's server labels are stale, so dispatch on the embed host alone
        return when (serverFamily(url.toHttpUrl().host)) {
            "voe" -> voeExtractor.videosFromUrl(url, prefix)
            "okru" -> okruExtractor.videosFromUrl(url, prefix)
            "filemoon" -> withContext(Dispatchers.IO) { filemoonExtractor.videosFromUrl(url.toEmbedUrl(), prefix = prefix) }
            "mp4upload" -> mp4uploadExtractor.videosFromUrl(url, headers, prefix = prefix)
            "uqload" -> uqloadExtractor.videosFromUrl(url, prefix)
            "doodstream" -> doodExtractor.videosFromUrl(url, prefix)
            "yourupload" -> yourUploadExtractor.videoFromUrl(url, headers = headers, prefix = prefix)
            "streamwish" -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "$prefix$it" })
            "vidguard" -> vidGuardExtractor.videosFromUrl(url, prefix = prefix)
            "mixdrop" -> mixDropExtractor.videosFromUrl(url, prefix = prefix)
            "mega" -> megaExtractor.videosFromUrl(url, prefix)
            // UniversalExtractor labels the video with the host itself
            else -> universalExtractor.videosFromUrl(url, headers)
        }.distinctBy { it.videoUrl }
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy<Video>(
                { it.videoTitle.contains(quality) },
                { RESOLUTION_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun getFilterList(): AnimeFilterList = Filters.FILTER_LIST

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = SERVER_NAMES,
            entryValues = SERVER_NAMES,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select(ANIME_SELECTOR).map(::animeFromElement),
        selectFirst(NEXT_PAGE_SELECTOR) != null,
    )

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.selectFirst(ANIME_LINK_SELECTOR)!!.absUrl("href"))
        title = element.selectFirst(ANIME_TITLE_SELECTOR)!!.text()
        thumbnail_url = element.imageUrl()
    }

    // lozad keeps the real image in data-src and a placeholder in src
    private fun Element.imageUrl(): String? = selectFirst("img")?.let { img ->
        img.absUrl("data-src").takeIf { it.isNotEmpty() } ?: img.absUrl("src")
    }?.takeIf { value -> value.isNotEmpty() && PLACEHOLDER_IMAGES.none { value.endsWith(it) } }

    // The state lives in the class: btn-estado estreno / btn-estado finalizado
    private fun parseStatus(element: Element?): Int {
        val value = element?.let { it.className() + " " + it.ownText() }?.lowercase().orEmpty()
        return when {
            "preestreno" in value -> SAnime.UNKNOWN
            "finaliz" in value -> SAnime.COMPLETED
            "estreno" in value || "emis" in value -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private fun serverFamily(host: String): String? {
        val value = host.lowercase().removePrefix("www.")
        return SERVER_FAMILIES.firstOrNull { (_, tokens) -> tokens.any { it in value } }?.first
    }

    // Mirrors rotate, so the preference stores the family rather than the domain
    private fun serverLabel(host: String): String {
        val value = host.lowercase().removePrefix("www.")
        return SERVER_LABELS[serverFamily(value)]
            ?: value.substringBefore(".").replaceFirstChar { it.titlecase() }
    }

    // data-player holds a base64 url, occasionally a full iframe tag
    private fun embedUrl(encoded: String): String? {
        val decoded = runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val value = if (decoded.contains("<iframe", ignoreCase = true)) {
            Jsoup.parseBodyFragment(decoded, baseUrl).selectFirst("iframe")?.absUrl("src")
        } else {
            decoded.trim()
        }?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = if (value.startsWith("//")) "https:$value" else value
        val httpUrl = normalized.toHttpUrlOrNull() ?: return null
        return normalized.takeIf { httpUrl.scheme == "https" || httpUrl.scheme == "http" }
    }

    companion object {
        private const val ANIME_SELECTOR = "div.row > div:has(a[href*=/anime/])"
        private const val ANIME_LINK_SELECTOR = "a[href*=/anime/]"
        private const val ANIME_TITLE_SELECTOR = "div.seriedetails > h2, div.seriedetails > h3"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination > li.active ~ li:has(a)"
        private const val LATEST_SELECTOR = "article > a[href*=/ver/]"
        private const val LATEST_TITLE_SELECTOR = "div.info > h3"
        private const val DETAIL_TITLE_SELECTOR = "h1"
        private const val DETAIL_ALT_TITLE_SELECTOR = "p.fs-6"
        private const val DETAIL_DESCRIPTION_SELECTOR = "p.my-2"
        private const val DETAIL_GENRE_SELECTOR = "a[href*=/genero/]"
        private const val DETAIL_STATUS_SELECTOR = "button.btn-estado:not(#follow_d)"
        private const val EPISODE_HEADING_SELECTOR = "h2.caph3"
        private const val EPISODE_SELECTOR = "a[href*=/ver/]"
        private const val SERVER_SELECTOR = "li#play-video > a.play-video"

        private val PLACEHOLDER_IMAGES = listOf("/img/anime.png", "/img/capblank.png")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_NAMES = listOf(
            "DoodStream", "Savefiles", "Mega", "MixDrop", "Voe", "Mp4upload",
            "FileMoon", "Okru", "StreamWish", "VidGuard", "Uqload", "YourUpload",
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p", "240p")
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480", "360", "240")

        private val EPISODE_TITLE_REGEX = Regex("""Cap[ií]tulo\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val EPISODE_SUFFIX_REGEX = Regex("""-episodio-(\d+(?:\.\d+)?)$""")
        private val EPISODE_PREFIX_REGEX = Regex("""^Episodio\s+[\d.]+\s*-\s*""", RegexOption.IGNORE_CASE)
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")

        private val SERVER_LABELS = mapOf(
            "doodstream" to "DoodStream",
            "mega" to "Mega",
            "mixdrop" to "MixDrop",
            "voe" to "Voe",
            "mp4upload" to "Mp4upload",
            "filemoon" to "FileMoon",
            "okru" to "Okru",
            "streamwish" to "StreamWish",
            "vidguard" to "VidGuard",
            "uqload" to "Uqload",
            "yourupload" to "YourUpload",
        )

        private val SERVER_FAMILIES = listOf(
            "voe" to listOf(
                "voe",
                "tubelessceliolymph",
                "simpulumlamerop",
                "urochsunloath",
                "nathanfromsubject",
                "yip.",
                "metagnathtuggers",
                "donaldlineelse",
            ),
            "okru" to listOf("ok.ru", "okru"),
            "filemoon" to listOf("filemoon", "moonplayer", "moviesm4u", "files.im", "byse"),
            "mp4upload" to listOf("mp4upload"),
            "uqload" to listOf("uqload"),
            "doodstream" to listOf(
                "doodstream", "dood.", "ds2play", "dsvplay", "doods.", "ds2video",
                "dooood", "d000d", "d0000d", "playmogo", "myvidplay", "vidply", "doply",
            ),
            "yourupload" to listOf("yourupload"),
            "streamwish" to listOf(
                "wishembed", "streamwish", "strwish", "wish", "kswplayer", "swhoi",
                "multimovies", "neko-stream", "swdyu", "iplayerhls", "streamgg",
            ),
            "vidguard" to listOf("vembed", "guard", "listeamed", "bembed", "vgfplay"),
            "mixdrop" to listOf("mixdrop", "mxdrop"),
            "mega" to listOf("mega.nz", "mega.co.nz"),
        )
    }
}
