package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.savefileextractor.SavefileExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.source.model.SAnimeSeasonUpdate
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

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

    override fun popularAnimeUrl(page: Int) = "$baseUrl/tendencias/page/$page/"

    override fun popularAnimeSelector() = latestUpdatesSelector()

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    // The episode listing at /ver/ holds episode cards, so the catalog stands in for the latest entries.
    override val latestUpdatesPath = "anime"

    override fun latestUpdatesNextPageSelector() = "div.pagination > *:last-child:not(span):not(.current)"

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        if (query.isNotBlank()) {
            return "$baseUrl/page/$page/".toHttpUrl().newBuilder().addQueryParameter("s", query.trim()).build().toString()
        }
        val path = listOf(
            filters.firstInstance<YearFilter>().path,
            filters.firstInstance<GenreFilter>().path,
            filters.firstInstance<SectionFilter>().path,
        ).first { it.isNotEmpty() }
        return "$baseUrl/$path/page/$page/"
    }

    override val fetchGenres = false

    override fun getFilterList() = filterList(intl)

    // Older episode pages use the DooPlay icon font for the series link, newer ones FontAwesome.
    override val animeMenuSelector = "div.pag_episodes div.item a[href] i.icon-bars, div.pag_episodes div.item a[href] i.fa-bars"

    override val episodeMovieText get() = intl["movie_episode"]

    override val episodeNumberRegex by lazy { Regex("""(\d+(?:\.\d+)?)$""") }

    override fun popularAnimeFromElement(element: Element): SAnime = super.popularAnimeFromElement(element).withFetchType()

    override fun searchAnimeFromElement(element: Element): SAnime = super.searchAnimeFromElement(element).withFetchType()

    override fun animeDetailsParse(document: Document): SAnime = super.animeDetailsParse(document).withFetchType()

    // Series pages group their episodes by season, which the app shows as separate entries; films stay single-episode.
    private fun SAnime.withFetchType() = apply {
        val isSeries = url.startsWith("/$SERIES_PATH/") && "#$SEASON_FRAGMENT" !in url
        fetch_type = if (isSeries) FetchType.Seasons else FetchType.Episodes
    }

    override suspend fun fetchAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        if (!fetchDetails && !fetchSeasons) return SAnimeSeasonUpdate(anime, seasons)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        val details = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url }.withFetchType() else anime
        return SAnimeSeasonUpdate(details, if (fetchSeasons) seasonList(document, details) else seasons)
    }

    private fun seasonList(document: Document, anime: SAnime): List<SAnime> = document.select(seasonListSelector)
        .mapNotNull { season ->
            val number = season.seasonNumber() ?: return@mapNotNull null
            SAnime.create().apply {
                url = "${anime.url}#$SEASON_FRAGMENT$number"
                title = seasonTitle(anime.title, season, number)
                thumbnail_url = anime.thumbnail_url
                // The app may show a season without fetching its details, so it starts with the series' ones.
                description = anime.description
                genre = anime.genre
                status = anime.status
                author = anime.author
                artist = anime.artist
                season_number = number.toDouble()
                fetch_type = FetchType.Episodes
            }
        }.sortedByDescending { it.season_number }

    private fun Element.seasonNumber() = selectFirst("span.se-t")?.text()?.toIntOrNull()

    // The player shows the entry's title, so a season keeps its series' name in front of the season's.
    private fun seasonTitle(seriesTitle: String, season: Element, number: Int): String {
        val name = season.selectFirst("span.title")?.ownText()?.ifEmpty { null } ?: intl.format("season_name", number)
        return "$seriesTitle - $name"
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = getRealAnimeDoc(client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup())
        // A season entry is its series page with the season number in the url fragment.
        val season = anime.url.substringAfter("#$SEASON_FRAGMENT", "").toIntOrNull()
        return SAnimeUpdate(
            anime = if (fetchDetails) seasonDetails(document, anime, season) else anime,
            episodes = if (fetchEpisodes) seasonEpisodes(document, season) else episodes,
        )
    }

    private fun seasonDetails(document: Document, anime: SAnime, season: Int?): SAnime {
        val details = animeDetailsParse(document).apply { url = anime.url }.withFetchType()
        val seasonElement = document.select(seasonListSelector).firstOrNull { it.seasonNumber() == season }
        if (seasonElement != null && season != null) details.title = seasonTitle(details.title, seasonElement, season)
        return details
    }

    private fun seasonEpisodes(document: Document, wanted: Int?): List<SEpisode> {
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
        return seasons
            .filter { wanted == null || it.seasonNumber() == wanted }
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

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        return document.select("ul#playeroptionsul li[data-post]").parallelCatchingFlatMap { player ->
            val label = player.selectFirst("span.title")?.text().orEmpty()
            hostersFromEmbed(playerEmbedUrl(player), label)
        }.filterNot { isBehindChallenge(it.internalData) }
            .parallelCatchingFlatMap { hoster -> if (isAvailable(hoster.internalData)) listOf(hoster) else emptyList() }
    }

    // These hosts answer every embed with Cloudflare's interactive check, which only a person can pass.
    private fun isBehindChallenge(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return CHALLENGE_HOSTS.any { it in host }
    }

    private val probeClient by lazy { client.newBuilder().callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build() }

    // A mirror whose host is gone or whose file was deleted would only show up as a server without
    // videos. Anything else, a Cloudflare check or a slow host included, stays.
    private suspend fun isAvailable(url: String): Boolean = try {
        val pageUrl = probeUrl(url)
        val page = probeClient.newCall(GET(pageUrl, headers.newBuilder().set("Referer", url).build())).await().use { response ->
            if (response.code in GONE_CODES) return false
            Jsoup.parse(response.peekBody(PROBE_PAGE_BYTES).string(), pageUrl)
        }
        val player = if (page.selectFirst(EMBED_FORM_SELECTOR) != null) postEmbedForm(page) else page
        !player.isRemovalNotice()
    } catch (e: UnknownHostException) {
        false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        true
    }

    // Filemoon and UPNShare pages are scripts that always load; only their APIs tell whether the file exists.
    private fun probeUrl(url: String): String {
        val embed = url.toHttpUrl()
        return when (serverOf(url)) {
            "Filemoon" -> "https://${embed.host}/api/videos/${embed.pathSegments.getOrNull(1)}/embed/details"
            "UPNShare" -> "https://${embed.host}/api/public/resolve?file1=${embed.fragment?.substringBefore("&")}&host=${embed.host}"
            else -> url
        }
    }

    // XFileSharing hosts (Uqload, SaveFiles) only tell whether the file still exists once their embed form is posted.
    private suspend fun postEmbedForm(page: Document): Document {
        val pageUrl = page.location().toHttpUrl()
        val form = FormBody.Builder()
            .add("op", "embed")
            .add("file_code", pageUrl.pathSegments.last().removeSuffix(".html").substringAfterLast('-'))
            .add("auto", "1")
            .add("referer", "")
            .build()
        val formHeaders = headers.newBuilder().set("Referer", pageUrl.toString()).build()
        return probeClient.newCall(POST("https://${pageUrl.host}/dl", formHeaders, form)).await().useAsJsoup()
    }

    // Removal notices are short pages; on a real player page these words only show up inside scripts.
    private fun Document.isRemovalNotice(): Boolean {
        val text = body().text()
        return REMOVAL_TEXT.containsMatchIn(title()) || (text.length < NOTICE_TEXT_LENGTH && REMOVAL_TEXT.containsMatchIn(text))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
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
            multiServerData(url)?.let { return multiServerHosters(it) }
        }
        return listOf(hoster(label, url))
    }

    // An embed that can't be read here still gets its own hoster, which the WebView extractor may play.
    private suspend fun multiServerData(url: String): MultiServerData? = try {
        client.newCall(GET(url, headers)).awaitSuccess().useAsJsoup().selectFirst("script#msp-data")?.data()?.parseAs()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Multiserver Pro lists every mirror per language and XORs each link with the page key `pk`
     * before base64-encoding it.
     */
    private fun multiServerHosters(player: MultiServerData): List<Hoster> = player.langs.flatMap { language ->
        language.items.map { hoster("${language.code} ${it.name}", decodeLink(it.url, player.pk).withLiveDomain()) }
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

    // luluvdo.com no longer resolves; lulustream.com redirects to Lulu's current domain.
    private fun String.withLiveDomain() = replace("://luluvdo.com/", "://lulustream.com/")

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
            "SaveFiles" -> savefileExtractor.videosFromUrl(url, "$label ")
            "Lulu" -> luluExtractor.videosFromUrl(url, "$label ")
            "Voe" -> voeExtractor.videosFromUrl(url, "$label ")
            "Mega" -> megaExtractor.videosFromUrl(url, "$label ").map { it.withSoftwareDecoding() }
            "Hexload" -> hexloadExtractor.videosFromUrl(url, "$label ")
            "UPNShare" -> unsExtractor.videosFromUrl(url, "$label ")
            "EarnVids" -> unsExtractor.videosFromEmbed(url, label)
            "HLS" -> listOf(Video(videoUrl = url, videoTitle = "$label HLS", headers = zillaHeaders(url)))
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
    private val savefileExtractor by lazy { SavefileExtractor(client, preferences) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val hexloadExtractor by lazy { HexloadExtractor(client, headers) }
    private val unsExtractor by lazy { UnsExtractor(client, headers) }

    // Zilla only serves its playlist parts to requests that look like its own player.
    private fun zillaHeaders(url: String) = headers.newBuilder()
        .set("Referer", "https://${url.toHttpUrl().host}/")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Dest", "empty")
        .build()

    // MEGA streams are decrypted by a local server, which hardware decoders often fail to keep up with.
    private fun Video.withSoftwareDecoding() = copy(mpvArgs = mpvArgs.filterNot { it.first == "hwdec" } + ("hwdec" to "no"))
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

    override val prefQualityTitle by lazy { intl["pref_quality_title"] }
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
        private const val PROBE_TIMEOUT_SECONDS = 10L
        private const val PROBE_PAGE_BYTES = 64 * 1024L
        private const val NOTICE_TEXT_LENGTH = 300
        private const val EMBED_FORM_SELECTOR = "form#F1[action=/dl]"
        private val REMOVAL_TEXT = Regex("deleted|removed|no longer available|not found", RegexOption.IGNORE_CASE)

        // 52x come from Cloudflare when the host behind it is down.
        private val GONE_CODES = setOf(404, 410, 521, 522, 523, 525, 530)
        private val CHALLENGE_HOSTS = listOf("dood", "d000d", "d0000d", "ds2play", "ds2video", "playmogo")
        private const val SEASON_FRAGMENT = "temporada-"
        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_DEFAULT = "SUB"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Filemoon"

        private val SERVERS = linkedMapOf(
            "StreamWish" to listOf("streamwish", "wish", "vibuxer", "swdyu", "iplayerhls", "streamgg"),
            "VidHide" to listOf("vidhide", "filelions", "streamhide", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet"),
            "Filemoon" to listOf("filemoon", "moonplayer", "byse"),
            "Uqload" to listOf("uqload"),
            "Mp4Upload" to listOf("mp4upload"),
            "StreamTape" to listOf("streamtape", "stape", "shavetape"),
            "MixDrop" to listOf("mixdrop", "mxdrop"),
            "SaveFiles" to listOf("savefiles"),
            "Lulu" to listOf("luluvid", "lulustream", "luluvdo", "lplaygo", "luplaylu"),
            // VOE hides behind ever-changing redirect domains; these are the ones the site uses.
            "Voe" to listOf("voe", "juliaeachsomeone", "loritrainingstate"),
            "Mega" to listOf("mega.nz"),
            "Hexload" to listOf("hexload"),
            "UPNShare" to listOf("uns.bio", "upnshare"),
            "EarnVids" to listOf("morencius", "vidhigh"),
            "HLS" to listOf("zilla-networks"),
        )
    }
}
