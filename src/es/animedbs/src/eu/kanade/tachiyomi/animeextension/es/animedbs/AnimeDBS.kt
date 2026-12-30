package eu.kanade.tachiyomi.animeextension.es.animedbs

import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import aniyomi.lib.rumbleextractor.RumbleExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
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
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AnimeDBS :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    // The site dropped its popularity order; recently updated series are the closest to it.
    override suspend fun getPopularAnime(page: Int): AnimesPage = directory("$baseUrl/anime?order=update&page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = directory("$baseUrl/anime?order=latest&page=$page")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/anime".toHttpUrl().newBuilder()
            .apply { if (query.isNotBlank()) addQueryParameter("s", query.trim()) }
            .applyFilters(filters)
            .addQueryParameter("page", page.toString())
            .build()
        return directory(url.toString())
    }

    override fun getFilterList() = filterList(intl)

    private suspend fun directory(url: String): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select(".listupd .bsx > a").map(::animeFromCard)
        return AnimesPage(animes, hasNextPage = document.selectFirst(".hpage a.r") != null)
    }

    private fun animeFromCard(link: Element) = SAnime.create().apply {
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.attr("title").ifEmpty { link.selectFirst(".tt h2")!!.text() }
        thumbnail_url = link.selectFirst("img")?.absUrl("src")
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetails(document) else anime,
            episodes = if (fetchEpisodes) document.select(".eplister li > a").map(::episodeFromRow) else episodes,
        )
    }

    private fun animeDetails(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.selectFirst("img.anime-overview-poster")?.absUrl("src")
        genre = document.select(".anime-overview-genres a").joinToString { it.text() }
        val info = document.select(".anime-overview dl div").associate { it.select("dt").text() to it.select("dd").text() }
        author = info["Estudio"]
        artist = info["Dirección"]
        status = when (info["Estado"]?.lowercase()) {
            "en emisión" -> SAnime.ONGOING
            "finalizado" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            // The synopsis sometimes opens with a link to an external episode list; only its own text matters.
            document.selectFirst("#anime-synopsis")?.ownText()?.takeIf(String::isNotEmpty)?.let { append(it) }
            document.selectFirst(".anime-overview-aliases p")?.text()?.takeIf(String::isNotEmpty)?.let {
                append("\n\n${intl.format("alternative_titles", it)}")
            }
            info.filterKeys { it in EXTRA_INFO }.forEach { (label, value) -> append("\n$label: $value") }
        }.trim()
    }

    private fun episodeFromRow(link: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(link.absUrl("href"))
        val number = link.selectFirst(".epl-num")!!.text()
        name = link.selectFirst(".epl-title")?.text() ?: intl.format("episode_name", number)
        episode_number = number.toFloatOrNull() ?: 1F
        date_upload = dateFormat.tryParse(link.selectFirst(".epl-date")?.text())
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()
        return mirrorHosters(document)
            .ifEmpty { buttonHosters(document) }
            .ifEmpty { tabHosters(document) }
    }

    private fun mirrorHosters(document: Document): List<Hoster> {
        val labels = document.select("select#mirror option").associate { it.attr("value") to it.text() }
        return document.select("template[data-mirror]").mapNotNull { mirror ->
            val player = mirror.selectFirst("video[src], iframe[src]") ?: return@mapNotNull null
            val url = player.absUrl("src")
            val server = if (player.tagName() == "video") Server.DIRECT else Server.from(url)
            val language = labels[mirror.attr("data-mirror")]?.substringAfterLast("-")?.trim()?.uppercase() ?: "SUB"
            hoster(url, language, server)
        }
    }

    // Some episodes embed their own server switcher, with one row of buttons per language.
    private fun buttonHosters(document: Document): List<Hoster> = document.select(".fila-idioma").flatMap { row ->
        val language = row.selectFirst(".tag-idioma")!!.text().uppercase()
        row.select("button[onclick^=cambiarServidor]").mapNotNull { button ->
            val url = button.attr("onclick").substringAfter('\'').substringBefore('\'')
            hoster(url, language, Server.from(url))
        }
    }

    // Older episodes keep the players in tabs and only tell the language in the title.
    private fun tabHosters(document: Document): List<Hoster> {
        val title = document.selectFirst("h1.entry-title")?.text().orEmpty()
        val language = if (title.contains("latino", ignoreCase = true)) "LAT" else "SUB"
        return document.select(".entry-content iframe").mapNotNull { player ->
            val url = player.absUrl("data-src").ifEmpty { player.absUrl("src") }
            hoster(url, language, Server.from(url))
        }
    }

    private fun hoster(url: String, language: String, server: Server): Hoster? {
        if (url.toHttpUrlOrNull()?.host?.removePrefix("www.") in DEAD_HOSTS) return null
        return Hoster(hosterUrl = url, hosterName = "$language ${server.label}", internalData = server.name)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val prefix = "${hoster.hosterName.substringBefore(' ')} "
        return when (Server.valueOf(hoster.internalData)) {
            Server.DIRECT -> listOf(Video(videoUrl = url, videoTitle = "$prefix${intl["server_direct"]}", headers = headers))
            Server.OKRU -> okruExtractor.videosFromUrl(url, prefix.trim())
            Server.MEGA -> megaExtractor.videosFromUrl(url, prefix)
            Server.BYSE -> filemoonExtractor.videosFromUrl(url, "${prefix}Byse ", headers, "$baseUrl/")
            Server.VOE -> voeExtractor.videosFromUrl(url, prefix)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url) { "${prefix}StreamWish $it" }
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url) { "${prefix}VidHide $it" }
            Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers, prefix)
            Server.YOURUPLOAD -> yourUploadExtractor.videoFromUrl(url, headers, prefix = prefix)
            Server.UQLOAD -> uqloadExtractor.videosFromUrl(url, prefix)
            Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(url, "${prefix}StreamTape")
            Server.PIXELDRAIN -> pixelDrainExtractor.videosFromUrl(pixelDrainFile(url), prefix)
            Server.DOODSTREAM -> doodExtractor.videosFromUrl(url, prefix.trim())
            Server.MIXDROP -> mixDropExtractor.videosFromUrl(url, prefix = prefix)
            Server.LULU -> luluExtractor.videosFromUrl(url, prefix)
            Server.RUMBLE -> rumbleExtractor.videosFromUrl(url, "${prefix}Rumble")
            Server.DAILYMOTION -> dailymotionExtractor.videosFromUrl(url, "${prefix}Dailymotion ")
            Server.OTHER -> universalExtractor.videosFromUrl(url, headers, prefix = prefix)
        }
    }

    // Some episodes go through a proxy that carries the Pixeldrain link in its "url" parameter.
    private fun pixelDrainFile(url: String) = (url.toHttpUrl().queryParameter("url") ?: url).substringBefore("?")

    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val rumbleExtractor by lazy { RumbleExtractor(client, headers) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val pixelDrainExtractor by lazy { PixelDrainExtractor() }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    private enum class Server(val label: String) {
        DIRECT("Directo"),
        OKRU("Okru"),
        MEGA("Mega"),
        BYSE("Byse"),
        VOE("Voe"),
        RUMBLE("Rumble"),
        DAILYMOTION("Dailymotion"),
        STREAMWISH("StreamWish"),
        VIDHIDE("VidHide"),
        MP4UPLOAD("Mp4Upload"),
        YOURUPLOAD("YourUpload"),
        UQLOAD("Uqload"),
        STREAMTAPE("StreamTape"),
        PIXELDRAIN("Pixeldrain"),
        DOODSTREAM("Doodstream"),
        MIXDROP("MixDrop"),
        LULU("Lulu"),
        OTHER("Otro"),
        ;

        companion object {
            fun from(url: String): Server {
                val host = url.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: return OTHER
                return when {
                    host == "ok.ru" -> OKRU
                    host == "mega.nz" || host == "mega.co.nz" -> MEGA
                    // Byse rotates its domains (bysetayico, bysebuho...), all under the same prefix.
                    host.startsWith("byse") || host.startsWith("filemoon.") -> BYSE
                    host == "voe.sx" -> VOE
                    host == "streamwish.to" || host == "hgcloud.to" -> STREAMWISH
                    host == "morencius.com" -> VIDHIDE
                    host == "mp4upload.com" -> MP4UPLOAD
                    host == "yourupload.com" -> YOURUPLOAD
                    host.startsWith("uqload.") -> UQLOAD
                    host == "streamtape.com" -> STREAMTAPE
                    host == "pixeldrain.com" || host == "mojon.latanime.org" -> PIXELDRAIN
                    host.startsWith("dood.") || host == "do7go.com" || host == "vide0.net" -> DOODSTREAM
                    host == "mxdrop.to" -> MIXDROP
                    host == "lulu.st" -> LULU
                    host == "rumble.com" -> RUMBLE
                    host.endsWith("dailymotion.com") -> DAILYMOTION
                    else -> OTHER
                }
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { it.hosterName.endsWith(server) },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = intl["pref_language_title"],
            summary = "%s",
            entries = listOf(intl["language_sub"], intl["language_latino"]),
            entryValues = listOf("SUB", "LAT"),
        )
        val servers = Server.entries.filter { it != Server.OTHER }
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = intl["pref_server_title"],
            summary = "%s",
            entries = servers.map { if (it == Server.DIRECT) intl["server_direct"] else it.label },
            entryValues = servers.map { it.label },
        )
    }

    companion object {
        private val EXTRA_INFO = setOf("Tipo", "Estreno", "Duración", "Episodios", "Temporada")

        // Old episodes still embed hosts that are gone or parked, or that no longer keep any of their files.
        private val DEAD_HOSTS = setOf(
            "animed.uns.bio",
            "azipcdn.com",
            "embedsb.com",
            "listeamed.net",
            "luluvdoo.com",
            "luluvid.com",
            "mixdroop.bz",
            "shibuyasubs.upns.online",
            "vgfplay.com",
            "videobin.co",
            "wishembed.pro",
        )

        private val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.forLanguageTag("es"))

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "SUB"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Directo"
    }
}
