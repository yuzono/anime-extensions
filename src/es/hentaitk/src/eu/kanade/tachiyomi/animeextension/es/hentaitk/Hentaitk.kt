package eu.kanade.tachiyomi.animeextension.es.hentaitk

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidhideextractor.VidHideStreamInterceptor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Hentaitk :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    private val vidHideStreamInterceptor = VidHideStreamInterceptor()

    override val streamInterceptors = listOf(vidHideStreamInterceptor)

    override suspend fun getPopularAnime(page: Int): AnimesPage = animePage("$baseUrl/hentais/page/$page/")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val tagFilter = filters.firstInstanceOrNull<TagFilter>()
        val typeFilter = filters.firstInstanceOrNull<TypeFilter>()
        val url = when {
            query.isNotBlank() -> baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("page/$page/")
                .addQueryParameter("s", query)
                .build()
                .toString()
            tagFilter != null && tagFilter.state != 0 -> "$baseUrl/${tagFilter.toUriPart()}page/$page/"
            typeFilter != null && typeFilter.state != 0 -> "$baseUrl/${typeFilter.toUriPart()}page/$page/"
            else -> "$baseUrl/hentais/page/$page/"
        }
        return animePage(url)
    }

    private suspend fun animePage(url: String): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(".video-section .item").mapNotNull { element ->
            val link = element.selectFirst(".post-header .post-title a") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text()
                thumbnail_url = element.selectFirst(".item-img img")?.let(::imageUrl)
            }
        }
        return AnimesPage(animes, document.selectFirst(".pagination a.next") != null)
    }

    // Thumbnails are lazy-loaded: src is a placeholder and the real image is in data-srcset/data-src
    private fun imageUrl(element: Element): String? {
        val largest = srcsetUrl(element.attr("data-srcset")) ?: srcsetUrl(element.attr("srcset"))
        return largest
            ?: element.absUrl("data-src").ifEmpty { null }
            ?: element.absUrl("src").takeUnless { it.isEmpty() || it.startsWith("data:") }
    }

    private fun srcsetUrl(srcset: String): String? = srcset.split(",").mapNotNull { candidate ->
        val parts = candidate.trim().split(WHITESPACE_REGEX)
        val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: return@mapNotNull null
        parts[0] to width
    }.maxByOrNull { it.second }?.first

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) animeDetails(anime) else anime,
        // Every entry is a single video, played from the entry's own page
        episodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Episode"
                    episode_number = 1F
                },
            )
        } else {
            episodes
        },
    )

    private suspend fun animeDetails(anime: SAnime): SAnime {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst(".video-info h1")?.text() ?: anime.title
            description = document.selectFirst(".video-details .post-entry p:not([style])")?.text()
            genre = document.select(".video-details .meta a").joinToString { it.text() }
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content") ?: anime.thumbnail_url
            status = SAnime.UNKNOWN
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()
        val tapes = document.select(".post-tape a.page-link")
        // Each tape (player tab) is its own page holding one embed
        val embeds = if (tapes.isEmpty()) {
            document.embedUrls()
        } else {
            coroutineScope {
                tapes.map { tape ->
                    async {
                        if (tape.hasClass("current")) {
                            document.embedUrls()
                        } else {
                            runCatching { client.get(tape.absUrl("href")).useAsJsoup().embedUrls() }.getOrDefault(emptyList())
                        }
                    }
                }.awaitAll().flatten()
            }.distinct()
        }

        val hosters = embeds.map { url ->
            val server = Server.find(url)
            Hoster(
                hosterUrl = url,
                hosterName = server?.label ?: hostName(url),
                internalData = server?.name.orEmpty(),
            )
        }

        // Only the preferred few load before the player opens
        return hosters.sortHosters().mapIndexed { index, hoster ->
            Hoster(
                hosterUrl = hoster.hosterUrl,
                hosterName = hoster.hosterName,
                internalData = hoster.internalData,
                lazy = index >= EAGER_HOSTERS,
            )
        }
    }

    private fun Document.embedUrls(): List<String> = select(".embed-responsive-item iframe[src]")
        .mapNotNull { it.absUrl("src").takeIf { url -> url.toHttpUrlOrNull() != null } }
        .distinct()

    private fun hostName(url: String): String = url.toHttpUrlOrNull()?.host?.removePrefix("www.")?.substringBefore('.')?.replaceFirstChar { it.uppercase() } ?: "Servidor"

    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers, vidHideStreamInterceptor) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return resolveVideos(url, hoster.internalData, hoster.hosterName).map { it.copy(internalData = url) }
    }

    // Re-resolve an expired stream URL by re-running the extractor on the stored embed URL
    override suspend fun fetchResolvedVideo(video: Video): Video? {
        val embedUrl = video.internalData.takeIf { it.isNotBlank() } ?: return null
        val server = Server.find(embedUrl)
        val fresh = resolveVideos(embedUrl, server?.name.orEmpty(), server?.label ?: hostName(embedUrl))
        return (fresh.firstOrNull { it.videoTitle == video.videoTitle } ?: fresh.firstOrNull())
            ?.copy(internalData = embedUrl, initialized = true)
    }

    private suspend fun resolveVideos(url: String, serverName: String, hosterName: String): List<Video> = when (Server.entries.firstOrNull { it.name == serverName }) {
        Server.OKRU -> okruExtractor.videosFromUrl(url)
        Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url) { "StreamWish - $it" }
        Server.FILELIONS -> streamWishExtractor.videosFromUrl(url) { "FileLions - $it" }
        Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url) { "VidHide - $it" }
        Server.VIDARA -> vidaraExtractor.videosFromUrl(url) { "Vidara - $it" }
        Server.VOE -> withContext(Dispatchers.IO) { voeExtractor.videosFromUrl(url) }
        Server.BYSE -> withContext(Dispatchers.IO) { filemoonExtractor.videosFromUrl(byseEmbedUrl(url), "Byse - ", headers) }
        Server.LULU -> withContext(Dispatchers.IO) { luluExtractor.videosFromUrl(url, "") }
        Server.DOOD -> withContext(Dispatchers.IO) { doodExtractor.videosFromUrl(url, "DoodStream") }
        Server.YOURUPLOAD -> withContext(Dispatchers.IO) { yourUploadExtractor.videoFromUrl(url, headers) }
        Server.STREAMTAPE -> withContext(Dispatchers.IO) { streamTapeExtractor.videosFromUrl(url, "StreamTape") }
        null -> withContext(Dispatchers.IO) { universalExtractor.videosFromUrl(url, headers, prefix = "$hosterName - ") }
    }

    // Byse only plays from its embed page (/e/<id>)
    private fun byseEmbedUrl(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val id = httpUrl.pathSegments.lastOrNull { it.isNotEmpty() } ?: return url
        return httpUrl.newBuilder().encodedPath("/e/$id").query(null).build().toString()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        // Known servers before the WebView fallback
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName == server }
                .thenByDescending { it.internalData.isNotEmpty() },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        TypeFilter(),
        AnimeFilter.Header("La busqueda por Tag ignora el filtro de Tipo"),
        TagFilter(),
    )

    private class TypeFilter :
        UriPartFilter(
            "Tipo",
            arrayOf(
                Pair("<Seleccionar>", ""),
                Pair("Hentais", "hentais/"),
                Pair("Audio Latino", "hentai-audio-latino/"),
                Pair("3D", "3d/"),
                Pair("JAV", "jav/"),
            ),
        )

    private class TagFilter :
        UriPartFilter(
            "Tags",
            arrayOf(
                Pair("<Seleccionar>", ""),
                Pair("3P", "video_tag/3p/"),
                Pair("4HR+", "video_tag/4hr/"),
                Pair("4P", "video_tag/4p/"),
                Pair("Abuse", "video_tag/abuse/"),
                Pair("Accion", "video_tag/accion/"),
                Pair("Affair", "video_tag/affair/"),
                Pair("Amateur", "video_tag/amateur/"),
                Pair("Anal", "video_tag/anal/"),
                Pair("Aventura", "video_tag/aventura/"),
                Pair("Bakunyuu", "video_tag/bakunyuu/"),
                Pair("BBW", "video_tag/bbw/"),
                Pair("Beautiful Girl", "video_tag/beautiful-girl/"),
                Pair("Best", "video_tag/best/"),
                Pair("Bestiality", "video_tag/bestiality/"),
                Pair("Big Tits", "video_tag/big-tits/"),
                Pair("Blow", "video_tag/blow/"),
                Pair("Bondage", "video_tag/bondage/"),
                Pair("Breasts", "video_tag/breasts/"),
                Pair("Bukkake", "video_tag/bukkake/"),
                Pair("Busty Fetish", "video_tag/busty-fetish/"),
                Pair("Butt", "video_tag/butt/"),
                Pair("Chantaje", "video_tag/chantaje/"),
                Pair("colegio", "video_tag/colegio/"),
                Pair("Comedia", "video_tag/comedia/"),
                Pair("Cosplay", "video_tag/cosplay/"),
                Pair("Cowgirl", "video_tag/cowgirl/"),
                Pair("Creampie", "video_tag/creampie/"),
                Pair("Cuckold", "video_tag/cuckold/"),
                Pair("Debut Production", "video_tag/debut-production/"),
                Pair("Deep Throating", "video_tag/deep-throating/"),
                Pair("Degeneracion Mental", "video_tag/degeneracion-mental/"),
                Pair("Digital Mosaic", "video_tag/digital-mosaic/"),
                Pair("Dirty Words", "video_tag/dirty-words/"),
                Pair("Documentary", "video_tag/documentary/"),
                Pair("Drama", "video_tag/drama/"),
                Pair("Entertainer", "video_tag/entertainer/"),
                Pair("Escolar", "video_tag/escolar/"),
                Pair("Facials", "video_tag/facials/"),
                Pair("Female College Student", "video_tag/female-college-student/"),
                Pair("Futanari", "video_tag/futanari/"),
                Pair("Gal", "video_tag/gal/"),
                Pair("Game Character", "video_tag/game-character/"),
                Pair("Gangbang", "video_tag/gangbang/"),
                Pair("Handjob", "video_tag/handjob/"),
                Pair("Hardcore", "video_tag/hardcore/"),
                Pair("Harem", "video_tag/harem/"),
                Pair("Hot Spring", "video_tag/hot-spring/"),
                Pair("Huge Butt", "video_tag/huge-butt/"),
                Pair("Humiliation", "video_tag/humiliation/"),
                Pair("Incest", "video_tag/incest/"),
                Pair("Incesto", "video_tag/incesto/"),
                Pair("Juguetes sexuales", "video_tag/juguetes-sexuales/"),
                Pair("Kimomen", "video_tag/kimomen/"),
                Pair("Kiss", "video_tag/kiss/"),
                Pair("Loli", "video_tag/loli/"),
                Pair("Lolicon", "video_tag/lolicon/"),
                Pair("Lotion", "video_tag/lotion/"),
                Pair("Maid", "video_tag/maid/"),
                Pair("Married Woman", "video_tag/married-woman/"),
                Pair("Masturbation", "video_tag/masturbation/"),
                Pair("Mature Woman", "video_tag/mature-woman/"),
                Pair("Milf", "video_tag/milf/"),
                Pair("Milfs", "video_tag/milfs/"),
                Pair("Misterio", "video_tag/misterio/"),
                Pair("Nakadashi", "video_tag/nakadashi/"),
                Pair("Nasty", "video_tag/nasty/"),
                Pair("Netorare", "video_tag/netorare/"),
                Pair("Ninfomana", "video_tag/ninfomana/"),
                Pair("OL", "video_tag/ol/"),
                Pair("Older Sister", "video_tag/older-sister/"),
                Pair("Omnibus", "video_tag/omnibus/"),
                Pair("Oppai", "video_tag/oppai/"),
                Pair("Orgía", "video_tag/orgia/"),
                Pair("Original Collaboration", "video_tag/original-collaboration/"),
                Pair("Other Fetish", "video_tag/other-fetish/"),
                Pair("POV", "video_tag/pov/"),
                Pair("Promiscuity", "video_tag/promiscuity/"),
                Pair("Prostitutes", "video_tag/prostitutes/"),
                Pair("publico", "video_tag/publico/"),
                Pair("Risky Mosaic", "video_tag/risky-mosaic/"),
                Pair("Romance", "video_tag/romance/"),
                Pair("School Girls", "video_tag/school-girls/"),
                Pair("Shaved", "video_tag/shaved/"),
                Pair("Shotacon", "video_tag/shotacon/"),
                Pair("Sister", "video_tag/sister/"),
                Pair("Slender", "video_tag/slender/"),
                Pair("Slut", "video_tag/slut/"),
                Pair("Solowork", "video_tag/solowork/"),
                Pair("Squirting", "video_tag/squirting/"),
                Pair("Subjectivity", "video_tag/subjectivity/"),
                Pair("Sumision", "video_tag/sumision/"),
                Pair("Sweat", "video_tag/sweat/"),
                Pair("Tentáculos", "video_tag/tentaculos/"),
                Pair("Titty Fuck", "video_tag/titty-fuck/"),
                Pair("Toy", "video_tag/toy/"),
                Pair("Trio", "video_tag/trio/"),
                Pair("Uniform", "video_tag/uniform/"),
                Pair("Violacion", "video_tag/violacion/"),
                Pair("Virgen", "video_tag/virgen/"),
                Pair("Yuri", "video_tag/yuri/"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
        )
    }

    private enum class Server(val label: String, val hosts: List<String>, val urlMarkers: List<String> = emptyList()) {
        VIDARA("Vidara", listOf("vidara")),
        BYSE("Byse", listOf("byse", "filemoon")),
        LULU("Lulu", listOf("lulu", "luplaylu", "lplaygo")),
        DOOD("DoodStream", listOf("dood", "d000d", "d0000d", "ds2play", "dsvplay", "myvidplay", "d-s.io")),
        VIDHIDE("VidHide", listOf("vidhide", "streamhide", "guccihide", "streamvid", "morencius")),
        FILELIONS("FileLions", listOf("lion")),
        STREAMWISH("StreamWish", listOf("wish")),
        VOE("Voe", listOf("voe.sx", "voe")),
        OKRU("Okru", listOf("ok.ru", "okru")),
        YOURUPLOAD("YourUpload", listOf("yourupload"), listOf("upload")),
        STREAMTAPE("StreamTape", listOf("streamtape", "stape")),
        ;

        companion object {
            fun find(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                val lowerUrl = url.lowercase()
                return entries.firstOrNull { server ->
                    server.hosts.any { it in host } || server.urlMarkers.any { it in lowerUrl }
                }
            }
        }
    }

    companion object {
        private const val EAGER_HOSTERS = 3

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "VidHide"
        private val SERVER_LIST = listOf("VidHide", "Byse", "Lulu", "DoodStream", "Vidara", "StreamWish", "FileLions", "Voe", "Okru", "YourUpload", "StreamTape")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = listOf("1080", "720", "480", "360")

        private val QUALITY_REGEX = Regex("""(\d+)p""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}
