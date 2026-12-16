package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.savefileextractor.SavefileExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AnimeOnlineNinja : DooPlay() {

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    override fun popularAnimeRequest(page: Int) = GET("$baseUrl/tendencias/page/$page/", headers)

    override fun popularAnimeSelector() = latestUpdatesSelector()

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    // The episode listing at /ver/ holds episode cards, so the catalog stands in for the latest entries.
    override val latestUpdatesPath = "anime"

    override fun latestUpdatesNextPageSelector() = "div.pagination > *:last-child:not(span):not(.current)"

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            val url = "$baseUrl/page/$page/".toHttpUrl().newBuilder().addQueryParameter("s", query.trim()).build()
            return GET(url, headers)
        }
        val path = listOf(
            filters.firstInstance<YearFilter>().path,
            filters.firstInstance<GenreFilter>().path,
            filters.firstInstance<SectionFilter>().path,
        ).first { it.isNotEmpty() }
        return GET("$baseUrl/$path/page/$page/", headers)
    }

    override val fetchGenres = false

    override fun getFilterList() = filterList(intl)

    // The site uses the DooPlay icon font instead of FontAwesome.
    override val animeMenuSelector = "div.pag_episodes div.item a[href] i.icon-bars"

    override val episodeMovieText get() = intl["movie_episode"]

    override val episodeNumberRegex by lazy { Regex("""(\d+(?:\.\d+)?)$""") }

    override fun popularAnimeFromElement(element: Element): SAnime = super.popularAnimeFromElement(element).withFetchType()

    override fun searchAnimeFromElement(element: Element): SAnime = super.searchAnimeFromElement(element).withFetchType()

    override fun animeDetailsParse(document: Document): SAnime = super.animeDetailsParse(document).withFetchType()

    // Series pages group their episodes by season, which the app shows as separate entries; films stay single-episode.
    private fun SAnime.withFetchType() = apply {
        fetch_type = if (url.startsWith("/$SERIES_PATH/")) FetchType.Seasons else FetchType.Episodes
    }

    override suspend fun getSeasonList(anime: SAnime): List<SAnime> {
        val document = client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().useAsJsoup()
        return document.select(seasonListSelector).mapNotNull { season ->
            val number = season.selectFirst("span.se-t")?.text()?.toIntOrNull() ?: return@mapNotNull null
            SAnime.create().apply {
                url = "${anime.url}#$SEASON_FRAGMENT$number"
                title = season.selectFirst("span.title")?.ownText()?.ifEmpty { null } ?: intl.format("season_name", number)
                thumbnail_url = anime.thumbnail_url
                season_number = number.toDouble()
                fetch_type = FetchType.Episodes
            }
        }.sortedByDescending { it.season_number }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = getRealAnimeDoc(response.useAsJsoup())
        val seasons = document.select(seasonListSelector)
        if (seasons.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(document.location())
                    episode_number = 1F
                    name = episodeMovieText
                },
            )
        }
        val wanted = response.request.url.fragment?.removePrefix(SEASON_FRAGMENT)
        return seasons
            .filter { wanted == null || it.selectFirst("span.se-t")?.text() == wanted }
            .flatMap { season -> season.select(episodeListSelector()).map(::seasonEpisode) }
            .sortedByDescending { it.episode_number }
    }

    private fun seasonEpisode(element: Element) = SEpisode.create().apply {
        val link = element.selectFirst("a[href]")!!
        val number = element.selectFirst("div.numerando")?.text()?.let(episodeNumberRegex::find)?.value
        setUrlWithoutDomain(link.attr("href"))
        episode_number = number?.toFloatOrNull() ?: 0F
        name = link.ownText().ifEmpty { intl.format("episode_name", number) }
        date_upload = episodeDateFormat.tryParse(element.selectFirst(episodeDateSelector)?.text())
    }

    private val episodeDateFormat = SimpleDateFormat("MMM. dd, yyyy", Locale.ENGLISH)

    override fun Document.getDescription(): String = select("$additionalInfoSelector div.wp-content p").eachText().joinToString("\n")

    override fun Element.getImageUrl(): String? = listOf(
        attr("abs:data-src"),
        attr("abs:data-lazy-src"),
        attr("abs:srcset").substringBefore(" "),
        attr("abs:src"),
    ).firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }

    override val additionalInfoItems = listOf("Título", "Temporadas", "Episodios", "Duración media")

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val document = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().useAsJsoup()
        return document.select("ul#playeroptionsul li[data-post]").parallelCatchingFlatMap { player ->
            val label = player.selectFirst("span.title")?.text().orEmpty()
            hostersFromEmbed(playerEmbedUrl(player), label)
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        return hostVideos(url, hoster.hosterName) ?: universalExtractor.videosFromUrl(url, headers, prefix = "${hoster.hosterName} ")
    }

    private suspend fun playerEmbedUrl(player: Element): String {
        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", player.attr("data-post"))
            .add("nume", player.attr("data-nume"))
            .add("type", player.attr("data-type"))
            .build()
        return client.newCall(POST("$baseUrl/wp-admin/admin-ajax.php", headers, body))
            .awaitSuccess()
            .parseAs<PlayerResponse>()
            .embedUrl
    }

    private suspend fun hostersFromEmbed(url: String, label: String): List<Hoster> {
        if (serverOf(url) == null) {
            val document = client.newCall(GET(url, headers)).awaitSuccess().useAsJsoup()
            document.selectFirst("script#msp-data")?.data()?.let { return multiServerHosters(it.parseAs()) }
        }
        return listOf(hoster(label, url))
    }

    /**
     * Multiserver Pro lists every mirror per language and XORs each link with the page key `pk`
     * before base64-encoding it.
     */
    private fun multiServerHosters(player: MultiServerData): List<Hoster> = player.langs.flatMap { language ->
        language.items.map { hoster("${language.code} ${it.name}", decodeLink(it.url, player.pk)) }
    }

    // Mirrors without a dedicated extractor fall back to a WebView, which is too heavy to run for every
    // mirror at once, so the player only loads them when picked.
    private fun hoster(name: String, url: String) = Hoster(hosterUrl = url, hosterName = name, internalData = url, lazy = serverOf(url) == null)

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { language.isNotEmpty() && it.hosterName.startsWith("$language ") }
                .thenByDescending { serverOf(it.internalData) != null }
                .thenByDescending { it.hosterName.contains(server, true) },
        )
    }

    private fun decodeLink(encoded: String, key: String): String {
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        return String(CharArray(bytes.size) { (bytes[it].toInt() and 0xff xor key[it % key.length].code).toChar() })
    }

    private fun serverOf(url: String): String? {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return null
        return SERVERS.entries.firstOrNull { (_, names) -> names.any { it in host } }?.key
    }

    private suspend fun hostVideos(url: String, label: String): List<Video>? {
        val server = serverOf(url) ?: return null
        return when (server) {
            "StreamWish" -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "$label:$it" })
            "VidHide" -> vidHideExtractor.videosFromUrl(url) { "$label:$it" }
            "Filemoon" -> filemoonExtractor.videosFromUrl(url, "$label:", headers)
            "Uqload" -> uqloadExtractor.videosFromUrl(url, label)
            "Mp4Upload" -> mp4uploadExtractor.videosFromUrl(url, headers, prefix = "$label ")
            "StreamTape" -> streamTapeExtractor.videosFromUrl(url, label)
            "MixDrop" -> mixDropExtractor.videosFromUrl(url, prefix = "$label ")
            "DoodStream" -> doodExtractor.videosFromUrl(url, label, false)
            "SaveFiles" -> savefileExtractor.videosFromUrl(url, "$label ")
            "Lulu" -> luluExtractor.videosFromUrl(url, "$label ")
            else -> null
        }
    }

    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val savefileExtractor by lazy { SavefileExtractor(client, preferences) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen)
        screen.addListPreference(
            key = PREF_LANG_KEY,
            title = intl["pref_language_title"],
            entries = listOf(intl["language_sub"], intl["language_latino"], intl["language_castilian"], intl["language_all"]),
            entryValues = listOf("SUB", "LAT", "ES", ""),
            default = PREF_LANG_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = intl["pref_server_title"],
            entries = SERVERS.keys.toList(),
            entryValues = SERVERS.keys.toList(),
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(prefQualityKey, prefQualityDefault)!!
        val language = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { language.isNotEmpty() && it.videoTitle.startsWith(language) }
                .thenByDescending { it.videoTitle.contains(server, true) }
                .thenByDescending { it.videoTitle.contains(quality) },
        )
    }

    override val prefQualityValues = arrayOf("480p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues

    @Serializable
    private class PlayerResponse(@SerialName("embed_url") val embedUrl: String)

    @Serializable
    private class MultiServerData(val pk: String, val langs: List<MultiServerLanguage>)

    @Serializable
    private class MultiServerLanguage(val code: String, val items: List<MultiServerItem>)

    @Serializable
    private class MultiServerItem(val name: String, val url: String)

    companion object {
        private const val SERIES_PATH = "anime"
        private const val SEASON_FRAGMENT = "temporada-"
        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_DEFAULT = "SUB"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "StreamWish"

        private val SERVERS = linkedMapOf(
            "StreamWish" to listOf("streamwish", "wish", "vibuxer", "swdyu", "iplayerhls", "streamgg"),
            "VidHide" to listOf("vidhide", "filelions", "streamhide", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet"),
            "Filemoon" to listOf("filemoon", "moonplayer", "byse"),
            "Uqload" to listOf("uqload"),
            "Mp4Upload" to listOf("mp4upload"),
            "StreamTape" to listOf("streamtape", "stape", "shavetape"),
            "MixDrop" to listOf("mixdrop", "mxdrop"),
            "DoodStream" to listOf("dood", "d000d", "d0000d", "ds2play", "ds2video"),
            "SaveFiles" to listOf("savefiles"),
            "Lulu" to listOf("luluvid", "lulustream", "luluvdo"),
        )
    }
}
