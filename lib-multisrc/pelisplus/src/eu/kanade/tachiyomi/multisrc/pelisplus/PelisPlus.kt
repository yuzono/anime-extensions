package eu.kanade.tachiyomi.multisrc.pelisplus

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamsilkextractor.StreamSilkExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

abstract class PelisPlus :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    val preferences by getPreferencesLazy()

    protected abstract fun popularAnimeUrl(page: Int): String

    protected abstract fun popularAnimeSelector(): String

    protected abstract fun popularAnimeFromElement(element: Element): SAnime

    protected abstract fun popularAnimeNextPageSelector(): String

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get(popularAnimeUrl(page)).useAsJsoup().toAnimesPage()

    private fun Document.toAnimesPage() = AnimesPage(
        select(popularAnimeSelector()).map(::popularAnimeFromElement),
        selectFirst(popularAnimeNextPageSelector()) != null,
    )

    protected abstract fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.get(searchAnimeUrl(page, query, filters)).useAsJsoup().toAnimesPage()

    protected abstract fun animeDetailsParse(document: Document): SAnime

    /** [pageUrl] is the anime page after redirects. */
    protected abstract fun parseEpisodeList(document: Document, pageUrl: String): List<SEpisode>

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val response = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK)
        val pageUrl = response.request.url.toString()
        val document = response.useAsJsoup()

        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) parseEpisodeList(document, pageUrl) else episodes,
        )
    }

    /**
     * A hoster for one server embed. [prefix] (usually the language) and [serverName] are passed
     * to [serverVideoResolver] when the hoster is loaded.
     */
    protected fun serverHoster(url: String, prefix: String = "", serverName: String = ""): Hoster {
        val name = listOf(prefix, serverName).filter(String::isNotBlank).joinToString(" ")
            .ifEmpty { url.toHttpUrlOrNull()?.host ?: url }
        return Hoster(
            hosterUrl = url,
            hosterName = name,
            internalData = HosterData(prefix, serverName).toJsonString(),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        return serverVideoResolver(hoster.hosterUrl, data.prefix, data.serverName)
    }

    @Serializable
    private class HosterData(val prefix: String, val serverName: String)

    /*--------------------------------Video extractors------------------------------------*/
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamlareExtractor by lazy { StreamlareExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val burstCloudExtractor by lazy { BurstCloudExtractor(client) }
    private val fastreamExtractor by lazy { FastreamExtractor(client, headers) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val streamSilkExtractor by lazy { StreamSilkExtractor(client) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    protected suspend fun serverVideoResolver(url: String, prefix: String = "", serverName: String = ""): List<Video> {
        val source = serverName.ifEmpty { url }
        return when (serverKey(source)) {
            "voe" -> voeExtractor.videosFromUrl(url, "$prefix ")

            "okru" -> okruExtractor.videosFromUrl(url, prefix)

            "filemoon" -> filemoonExtractor.videosFromUrl(url, prefix = "$prefix Filemoon:")

            "amazon" -> {
                val body = client.get(url, CacheControl.FORCE_NETWORK).useAsJsoup()
                val shareId = body.selectFirst("script:containsData(var shareId)")?.data()
                    ?.substringAfter("shareId = \"")?.substringBefore("\"")?.takeIf { it.isNotBlank() } ?: return emptyList()
                val amazonApiJson = client.get("https://www.amazon.com/drive/v1/shares/$shareId?resourceVersion=V2&ContentType=JSON&asset=ALL", CacheControl.FORCE_NETWORK).useAsJsoup()
                val epId = amazonApiJson.toString().substringAfter("\"id\":\"").substringBefore("\"")
                val amazonApi = client.get("https://www.amazon.com/drive/v1/nodes/$epId/children?resourceVersion=V2&ContentType=JSON&limit=200&sort=%5B%22kind+DESC%22%2C+%22modifiedDate+DESC%22%5D&asset=ALL&tempLink=true&shareId=$shareId", CacheControl.FORCE_NETWORK).useAsJsoup()
                val videoUrl = amazonApi.toString().substringAfter("\"FOLDER\":").substringAfter("tempLink\":\"").substringBefore("\"")
                listOf(Video(videoUrl = videoUrl, videoTitle = "$prefix Amazon"))
            }

            "uqload" -> uqloadExtractor.videosFromUrl(url, "$prefix ")

            "mp4upload" -> mp4uploadExtractor.videosFromUrl(url, headers, prefix = "$prefix ")

            "streamwish" -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "$prefix StreamWish:$it" })

            "doodstream" -> doodExtractor.videosFromUrl(url, "$prefix DoodStream")

            "streamlare" -> streamlareExtractor.videosFromUrl(url, prefix)

            "yourupload" -> yourUploadExtractor.videoFromUrl(url, headers = headers, prefix = "$prefix ")

            "burstcloud" -> burstCloudExtractor.videoFromUrl(url, headers = headers, prefix = "$prefix ")

            "fastream" -> fastreamExtractor.videosFromUrl(url, prefix = "$prefix Fastream:")

            "upstream" -> upstreamExtractor.videosFromUrl(url, prefix = "$prefix ")

            "streamsilk" -> streamSilkExtractor.videosFromUrl(url, videoNameGen = { "$prefix StreamSilk:$it" })

            "streamtape" -> streamTapeExtractor.videosFromUrl(url, quality = "$prefix StreamTape")

            "vidhide" -> vidHideExtractor.videosFromUrl(url, videoNameGen = { "$prefix - VidHide:$it" })

            "vidguard" -> vidGuardExtractor.videosFromUrl(url, prefix = "$prefix ")

            else -> universalExtractor.videosFromUrl(url, headers, prefix = "$prefix ")
        }
    }

    /** The [conventions] key of the server [source] (a server name or url) names, or null. */
    private fun serverKey(source: String): String? {
        val lowercase = source.lowercase()
        return conventions.firstOrNull { (_, names) -> names.any { it.lowercase() in lowercase } }?.first
    }

    /** Whether this hoster is the preferred [server], by name or by a known alias of its name or url. */
    protected fun Hoster.isServer(server: String): Boolean {
        if (hosterName.contains(server, true)) return true
        val key = serverKey(server) ?: return false
        return (serverKey(hosterName) ?: serverKey(hosterUrl)) == key
    }

    private val conventions = listOf(
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "okru" to listOf("ok.ru", "okru"),
        "filemoon" to listOf("filemoon", "moonplayer", "moviesm4u", "files.im"),
        "amazon" to listOf("amazon", "amz"),
        "uqload" to listOf("uqload"),
        "mp4upload" to listOf("mp4upload"),
        "streamwish" to listOf("wishembed", "streamwish", "strwish", "wish", "Kswplayer", "Swhoi", "Multimovies", "Uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg"),
        "doodstream" to listOf("doodstream", "dood.", "ds2play", "doods.", "ds2video", "dooood", "d000d", "d0000d"),
        "streamlare" to listOf("streamlare", "slmaxed"),
        "yourupload" to listOf("yourupload", "upload"),
        "burstcloud" to listOf("burstcloud", "burst"),
        "fastream" to listOf("fastream"),
        "upstream" to listOf("upstream"),
        "streamsilk" to listOf("streamsilk"),
        "streamtape" to listOf("streamtape", "stp", "stape", "shavetape"),
        "vidhide" to listOf("ahvsh", "streamhide", "guccihide", "streamvid", "vidhide", "kinoger", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet"),
        "vidguard" to listOf("vembed", "guard", "listeamed", "bembed", "vgfplay"),
    )

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.isServer(server) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { REGEX_RESOLUTION.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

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
        val REGEX_LINK = """https?://(www\.)?[-a-zA-Z0-9@:%._+~#=]{1,256}\.[a-zA-Z0-9()]{1,6}\b([-a-zA-Z0-9()@:%_+.~#?&/=]*)""".toRegex()
        val REGEX_RESOLUTION = """(\d+)p""".toRegex()

        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_DEFAULT = "VidHide"
        val SERVER_LIST = arrayOf(
            "YourUpload", "BurstCloud", "Voe", "Mp4Upload", "Doodstream",
            "Upload", "Upstream", "StreamTape", "Amazon",
            "Fastream", "Filemoon", "StreamWish", "Okru", "Streamlare",
            "VidGuard", "VidHide", "StreamHide", "Tomatomatela",
        )

        const val PREF_QUALITY_KEY = "preferred_quality"
        const val PREF_QUALITY_DEFAULT = "1080"
        val QUALITY_LIST = arrayOf("1080", "720", "480", "360")
    }

    fun fetchUrls(text: String?): List<String> {
        if (text.isNullOrEmpty()) {
            return listOf()
        }
        return REGEX_LINK.findAll(text).map { it.value.trim().removeSurrounding("\"") }.toList()
    }

    fun String.getLang(): String = when {
        arrayOf("0", "lat").any(this) -> "[LAT]"
        arrayOf("1", "cast").any(this) -> "[CAST]"
        arrayOf("2", "eng", "sub").any(this) -> "[SUB]"
        else -> ""
    }

    private fun Array<String>.any(url: String): Boolean = this.any { url.contains(it, ignoreCase = true) }
}
