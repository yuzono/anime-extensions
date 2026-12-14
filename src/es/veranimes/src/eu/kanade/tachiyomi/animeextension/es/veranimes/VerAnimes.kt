package eu.kanade.tachiyomi.animeextension.es.veranimes

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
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
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.decodeHexToString
import keiyoushi.utils.get
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document

@Source
abstract class VerAnimes :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf(
            "StreamWish",
            "Voe",
            "Okru",
            "YourUpload",
            "FileLions",
            "StreamHideVid",
            "VidGuard",
            "Filemoon",
            "Doodstream",
            "Lulu",
            "Uqload",
            "MixDrop",
            "Mp4Upload",
        )
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/animes?orden=desc&pag=$page", headers).useAsJsoup()
        return parseLibrary(document)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/animes?estado=en-emision&orden=desc&pag=$page", headers).useAsJsoup()
        return parseLibrary(document)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val params = VerAnimesFilters.getSearchParameters(filters)

        val url = when {
            query.isNotBlank() -> "$baseUrl/animes?buscar=$query&pag=$page"
            params.filter.isNotBlank() -> "$baseUrl/animes${params.getQuery()}&pag=$page"
            else -> "$baseUrl/animes?orden=desc&pag=$page"
        }

        val document = client.get(url, headers).useAsJsoup()
        return parseLibrary(document)
    }

    private fun parseLibrary(document: Document): AnimesPage {
        val elements = document.select("article.li figure a")
        val nextPage = document.select(".pag li a[title*=Siguiente]").any()
        val animeList = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.attr("abs:href"))
                title = element.attr("title")
                thumbnail_url = element.selectFirst("img")!!.attr("abs:data-src")
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url, headers).useAsJsoup()
        return SAnimeUpdate(
            anime = animeDetailsParse(document),
            episodes = episodeListParse(document),
        )
    }

    private fun animeDetailsParse(document: Document): SAnime {
        val animeDetails = SAnime.create().apply {
            title = document.selectFirst(".ti h1")?.text()?.trim() ?: ""
            description = document.selectFirst(".r .tx p")?.text()
            genre = document.select(".gn li a").joinToString { it.text() }
            thumbnail_url = document.selectFirst(".info figure img")?.attr("abs:data-src")
            status = when {
                document.select(".em").any() -> SAnime.ONGOING
                document.select(".fi").any() -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            document.select(".info .u:not(.sp) > li").map { it.text() }.forEach { textContent ->
                when {
                    "Estudio" in textContent -> author = textContent.substringAfter("Estudio(s):").trim()
                    "Producido" in textContent -> artist = textContent.substringAfter("Producido por:").trim()
                }
            }
        }
        return animeDetails
    }

    private fun episodeListParse(document: Document): List<SEpisode> {
        val scriptEps = document.selectFirst("script:containsData(var eps =)")?.data() ?: return emptyList()
        val slug = document.select("*[data-sl]").attr("data-sl")
        return scriptEps.substringAfter("var eps = ").substringBefore(";").trim().parseAs<List<String>>().map {
            SEpisode.create().apply {
                episode_number = it.toFloat()
                name = "Episodio $it"
                setUrlWithoutDomain("/ver/$slug-$it")
            }
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, headers).useAsJsoup()
        val opt = document.select(".opt").attr("data-encrypt")
        val mediaType = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        val body = "acc=opt&i=$opt".toRequestBody(mediaType)
        val request = Request.Builder()
            .url("$baseUrl/process")
            .post(body)
            .addHeader("content-type", "application/x-www-form-urlencoded; charset=UTF-8")
            .addHeader("referer", document.location())
            .addHeader("x-requested-with", "XMLHttpRequest")
            .build()

        val serversDocument = client.newCall(request).awaitSuccess().useAsJsoup()

        return serversDocument.select("li")
            .map {
                val link = it.attr("encrypt").decodeHexToString()
                Hoster(hosterUrl = link, hosterName = it.attr("title"))
            }.distinctBy { it.hosterUrl }
    }

    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when {
            arrayOf("bysesukior").any(url) -> filemoonExtractor.videosFromUrl(url)
            arrayOf("dooodster").any(url) -> doodExtractor.videosFromUrl(url)
            arrayOf("luluvdo").any(url) -> luluExtractor.videosFromUrl(url, "")
            arrayOf("uqload").any(url) -> uqloadExtractor.videosFromUrl(url)
            arrayOf("mixdrop").any(url) -> mixDropExtractor.videosFromUrl(url)
            arrayOf("mp4upload").any(url) -> mp4uploadExtractor.videosFromUrl(url, headers)
            arrayOf("ok.ru", "okru").any(url) -> okruExtractor.videosFromUrl(url)
            arrayOf("filelions", "lion", "fviplions").any(url) -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "FileLions:$it" })
            arrayOf("wishembed", "streamwish", "strwish", "wish").any(url) -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish:$it" })
            arrayOf("vidhide", "streamhide", "guccihide", "streamvid").any(url) -> vidHideExtractor.videosFromUrl(url)
            arrayOf("voe").any(url) -> voeExtractor.videosFromUrl(url)
            arrayOf("yourupload", "upload").any(url) -> yourUploadExtractor.videoFromUrl(url, headers = headers)
            arrayOf("vembed", "guard", "listeamed", "bembed", "vgfplay").any(url) -> vidGuardExtractor.videosFromUrl(url)
            else -> universalExtractor.videosFromUrl(url, headers)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun getFilterList(): AnimeFilterList = VerAnimesFilters.FILTER_LIST

    private fun Array<String>.any(url: String): Boolean = this.any { url.contains(it, ignoreCase = true) }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
