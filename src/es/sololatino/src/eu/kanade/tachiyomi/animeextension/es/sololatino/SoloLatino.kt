package eu.kanade.tachiyomi.animeextension.es.sololatino

import android.util.Base64
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.FormBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class SoloLatino : DooPlay() {

    // ============================== Popular ===============================
    override fun popularAnimeUrl(page: Int) = "$baseUrl/tendencias/page/$page"

    override fun popularAnimeSelector() = "article.item"

    override fun latestUpdatesUrl(page: Int) = "$baseUrl/pelicula/estrenos/page/$page"

    override fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    override fun latestUpdatesSelector() = popularAnimeSelector()

    override fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val img = element.selectFirst("img")!!
        val url = element.selectFirst("a")?.attr("href") ?: element.attr("href")
        setUrlWithoutDomain(url)
        title = img.attr("alt")
        thumbnail_url = img.attr("data-srcset")
    }

    override fun popularAnimeNextPageSelector(): String = "div.pagMovidy a"

    override fun episodeListParse(document: Document): List<SEpisode> {
        val seasonList = document.select("div#seasons div.se-c")
        return if (seasonList.isEmpty()) {
            SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                episode_number = 1F
                name = episodeMovieText
                date_upload = document.selectFirst("span.date")?.text().let(dateFormat::tryParse)
            }.let(::listOf)
        } else {
            seasonList.flatMap(::getSeasonEpisodes).reversed()
        }
    }

    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.attr("data-season")
        return season.select("ul.episodios li").mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }
    }

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val epNum = element.selectFirst("div.numerando")?.text()
            ?.trim()
            ?.let { episodeNumberRegex.find(it)?.groupValues?.last() } ?: "0"

        val href = element.selectFirst("a[href]")!!.attr("href")
        val episodeName = element.selectFirst("div.epst")?.text() ?: "Sin título"

        episode_number = epNum.toFloatOrNull() ?: 0F
        date_upload = element.selectFirst("span.date")?.text().let(dateFormat::tryParse)

        name = "T$seasonName - Episodio $epNum: $episodeName"
        setUrlWithoutDomain(href)
    }

    override val episodeMovieText = "Película"

    override val episodeSeasonPrefix = "Temporada"
    override val prefQualityTitle = "Calidad preferida"

    // ============================ Video Links =============================
    override val playerOptionSelector = "[data-type][data-post][data-nume]"

    override suspend fun hosterListParse(document: Document): List<Hoster> {
        val pageUrl = document.location()
        val iframe = document.selectFirst(".pframe > iframe[src]")
        val options = document.select(playerOptionSelector)
        // No player options: the page embeds the player itself
        if (options.isEmpty()) return listOfNotNull(iframe?.let { playerHoster(it, "Player", pageUrl) })

        // The embedded player stands in for an option that gives no links
        val iframeUrl = iframe?.attr("src").orEmpty()
        return options.mapIndexed { index, option ->
            val name = playerName(option).ifEmpty { "Player ${index + 1}" }
            playerHoster(option.clone().attr(EMBEDDED_PLAYER_ATTR, iframeUrl), name, pageUrl)
        }
    }

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val links = if (player.tagName() == "iframe") {
            embeddedPlayerLinks(player.attr("src"), pageUrl)
        } else {
            playerOptionLinks(player, pageUrl).filter { it.first.isNotBlank() }.ifEmpty {
                val iframeUrl = player.attr(EMBEDDED_PLAYER_ATTR)
                if (iframeUrl.isEmpty()) emptyList() else embeddedPlayerLinks(iframeUrl, pageUrl)
            }
        }

        return links.filter { it.first.isNotBlank() }.parallelCatchingFlatMap { (link, languageCode) ->
            extractVideos(link, languageCode)
        }
    }

    private suspend fun playerOptionLinks(player: Element, referer: String): List<Pair<String, String>> = try {
        val postParams = mapOf(
            "action" to "doo_player_ajax",
            "post" to player.attr("data-post"),
            "nume" to player.attr("data-nume"),
            "type" to player.attr("data-type"),
        )
        val presp = httpPost("$baseUrl/wp-admin/admin-ajax.php", postParams, referer)
        val iframeUrl = getFirstMatch(IFRAME_SRC_REGEX, presp)
        val bData = httpGet(iframeUrl, referer)

        parseLinks(bData)
    } catch (e: Exception) {
        Log.e("SoloLatino", "Error al obtener los enlaces: $e")
        emptyList()
    }

    private suspend fun embeddedPlayerLinks(iframeUrl: String, referer: String): List<Pair<String, String>> {
        val links = parseLinks(httpGet(iframeUrl, referer)).filter { it.first.isNotBlank() }
        return if (links.isEmpty() && iframeUrl.contains("xyz")) listOf(Pair(iframeUrl, "unknown")) else links
    }

    private suspend fun httpGet(url: String, referer: String? = null): String {
        val headers = headersBuilder().apply {
            referer?.let { set("Referer", it) }
        }.build()

        return client.get(url, headers, CacheControl.FORCE_NETWORK).bodyString()
    }

    private suspend fun httpPost(url: String, params: Map<String, String>, referer: String): String {
        val formBody = FormBody.Builder().apply {
            params.forEach { (key, value) -> add(key, value) }
        }.build()

        val headers = headersBuilder().apply {
            set("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            set("X-Requested-With", "XMLHttpRequest")
            set("Referer", referer)
        }.build()

        return client.post(url, headers, formBody).bodyString()
    }

    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }

    private suspend fun extractVideos(url: String, lang: String): List<Video> {
        val prefix = if (lang == "unknown") "[UNK]" else lang
        val matched = conventions.firstOrNull { (_, names) -> names.any { it.lowercase() in url.lowercase() } }?.first
        return when (matched) {
            "streamwish" -> streamWishExtractor.videosFromUrl(url, videoNameGen = { "$prefix StreamWish:$it" })
            "uqload" -> uqloadExtractor.videosFromUrl(url, prefix)
            "vidguard" -> vidGuardExtractor.videosFromUrl(url, "$prefix ")
            "doodstream" -> doodExtractor.videosFromUrl(url, "$prefix ")
            "voe" -> voeExtractor.videosFromUrl(url, "$prefix ")
            "filemoon" -> filemoonExtractor.videosFromUrl(url, prefix = "$prefix Filemoon:")
            "vidhide" -> vidHideExtractor.videosFromUrl(url, videoNameGen = { "$prefix - VidHide:$it" })
            else -> emptyList()
        }
    }

    private val conventions = listOf(
        "streamwish" to listOf("wishembed", "streamwish", "strwish", "wish", "Kswplayer", "Swhoi", "Multimovies", "Uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg"),
        "uqload" to listOf("uqload"),
        "vidguard" to listOf("vembed", "guard", "listeamed", "bembed", "vgfplay"),
        "doodstream" to listOf("doodstream", "dood.", "ds2play", "doods.", "ds2video", "dooood", "d000d", "d0000d"),
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "filemoon" to listOf("filemoon", "moonplayer", "moviesm4u", "files.im"),
        "vidhide" to listOf("ahvsh", "streamhide", "guccihide", "streamvid", "vidhide", "kinoger", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet"),
    )

    private fun getFirstMatch(regex: Regex, input: String): String = regex.find(input)?.groupValues?.get(1) ?: ""

    private fun parseLinks(htmlContent: String): List<Pair<String, String>> {
        val links = mutableListOf<Pair<String, String>>()
        val doc: Document = Jsoup.parse(htmlContent)

        extractNewExtractorLinks(doc, htmlContent)?.let { newLinks ->
            newLinks.forEach { links.add(it) }
        }
        extractOldExtractorLinks(doc)?.let { oldLinks ->
            oldLinks.forEach { links.add(Pair(it, "unknown")) }
        }

        return links
    }

    private fun resolveDataLink(rawExpression: String?): String? {
        if (rawExpression.isNullOrBlank()) return null

        var expr = rawExpression.trim().trimEnd(';')

        fun String.removeOuterCall(prefix: String): String? {
            if (!this.startsWith(prefix, ignoreCase = true) || !this.endsWith(')')) return null
            val start = indexOf('(')
            val end = lastIndexOf(')')
            if (start == -1 || end == -1 || end <= start) return null
            return substring(start + 1, end).trim()
        }

        fun String.trimMatchingQuotes(): String = if ((startsWith('"') && endsWith('"')) || (startsWith('\'') && endsWith('\''))) {
            substring(1, length - 1)
        } else {
            this
        }

        while (true) {
            when {
                expr.removeOuterCall("JSON.parse") != null -> {
                    expr = expr.removeOuterCall("JSON.parse")!!
                }
                expr.removeOuterCall("window.JSON.parse") != null -> {
                    expr = expr.removeOuterCall("window.JSON.parse")!!
                }
                expr.removeOuterCall("decodeURIComponent") != null -> {
                    val inner = expr.removeOuterCall("decodeURIComponent")!!.trimMatchingQuotes()
                    expr = runCatching { URLDecoder.decode(inner, "UTF-8") }
                        .getOrElse { return null }
                }
                expr.removeOuterCall("window.decodeURIComponent") != null -> {
                    val inner = expr.removeOuterCall("window.decodeURIComponent")!!.trimMatchingQuotes()
                    expr = runCatching { URLDecoder.decode(inner, "UTF-8") }
                        .getOrElse { return null }
                }
                expr.removeOuterCall("atob") != null -> {
                    val inner = expr.removeOuterCall("atob")!!.trimMatchingQuotes()
                    expr = runCatching {
                        String(Base64.decode(inner, Base64.DEFAULT))
                    }.getOrElse { return null }
                }
                expr.removeOuterCall("window.atob") != null -> {
                    val inner = expr.removeOuterCall("window.atob")!!.trimMatchingQuotes()
                    expr = runCatching {
                        String(Base64.decode(inner, Base64.DEFAULT))
                    }.getOrElse { return null }
                }
                else -> break
            }
        }

        expr = expr.trim().trimMatchingQuotes()

        return expr.takeIf { it.isNotBlank() }
    }

    private fun extractNewExtractorLinks(doc: Document, htmlContent: String): MutableList<Pair<String, String>>? {
        val links = mutableListOf<Pair<String, String>>()

        val scriptData = doc.select("script")
            .asSequence()
            .map(Element::data)
            .firstOrNull { it.contains("dataLink") }

        val rawExpression = scriptData?.let {
            getFirstMatch(DATA_LINK_REGEX, it)
        } ?: getFirstMatch(DATA_LINK_REGEX, htmlContent)

        val jsonPayload = resolveDataLink(rawExpression) ?: return null

        val items = runCatching {
            jsonPayload.parseAs<List<Item>>()
        }.getOrElse {
            Log.e("SoloLatino", "No se pudo parsear dataLink", it)
            return null
        }

        val langs = mapOf("LAT" to "[LAT]", "ESP" to "[CAST]", "SUB" to "[SUB]")

        items.forEach { item ->
            val languageCode = langs[item.video_language] ?: "unknown"

            item.sortedEmbeds.forEach { embed ->
                if (!embed.type.equals("video", ignoreCase = true)) return@forEach

                val decryptedLink = decryptEmbedLink(embed.link)

                decryptedLink?.let { links.add(it to languageCode) }
            }
        }

        return links.ifEmpty { null }
    }

    private fun decryptEmbedLink(rawLink: String?): String? {
        if (rawLink.isNullOrBlank()) return null

        val link = rawLink.trim()
        if (link.startsWith("http", true)) return link

        CryptoAES.decryptCbcIV(link, AES_KEY)?.takeIf { it.isNotBlank() }?.let { return it }
        CryptoAES.decrypt(link, AES_KEY).takeIf { it.isNotBlank() }?.let { return it }

        decodeJwtLink(link)?.takeIf { it.isNotBlank() }?.let { return it }

        return null
    }

    private fun decodeJwtLink(token: String): String? {
        val segments = token.split('.')
        if (segments.size < 2) return null

        val payload = segments[1].padBase64Url()

        return runCatching {
            val decoded = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP)
            val element = String(decoded).parseAs<JsonElement>()
            val obj = element.jsonObject

            val link = obj["link"]?.jsonPrimitive?.contentOrNull
            val nestedLink = obj["data"]?.jsonObject?.get("link")?.jsonPrimitive?.contentOrNull

            link ?: nestedLink
        }.getOrNull()
    }

    private fun String.padBase64Url(): String {
        val padding = (4 - length % 4) % 4
        return this + "=".repeat(padding)
    }

    private fun extractOldExtractorLinks(doc: Document): List<String>? {
        val links = mutableListOf<String>()
        doc.getElementsByTag("li").forEach { link ->
            runCatching {
                val onclickAttr = link.attr("onclick")
                val decoded = getFirstMatch("""\.php\?link=(.+?)&servidor=""".toRegex(), onclickAttr)
                links.add(String(Base64.decode(decoded, Base64.DEFAULT)))

                extractPlayerLink(onclickAttr, """go_to_playerVast\('(.+?)'""")?.let { links.add(it) }
                extractPlayerLink(onclickAttr, """go_to_player\('(.+?)'""")?.let { links.add(it) }
            }.onFailure {
                Log.e("SoloLatino", "Error al procesar enlace antiguo: ${it.message}")
            }
        }
        return links.ifEmpty { null }
    }

    private fun extractPlayerLink(onclickAttr: String, pattern: String): String? = pattern.toRegex().find(onclickAttr)?.groupValues?.get(1)

    // ============================== Filters ===============================
    override val fetchGenres = false
    override fun getFilterList() = SoloLatinoFilters.FILTER_LIST

    // ============================== Search ================================

    override fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    override fun searchAnimeSelector() = popularAnimeSelector()

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val params = SoloLatinoFilters.getSearchParameters(filters)
        val path = when {
            params.genre.isNotBlank() -> {
                when (params.genre) {
                    "animes" -> "/genres_animes"
                    "peliculas" -> "/genres"
                    "series" -> "/genres_series"
                    "tendencias", "ratings", "genre_series/toons" -> "/${params.genre}"
                    else -> "/genres/${params.genre}"
                }
            }

            params.platform.isNotBlank() -> "/network/${params.platform}"

            params.year.isNotBlank() -> "/year/${params.year}"

            query.isNotBlank() -> "/?s=${URLEncoder.encode(query, "UTF-8")}"

            else -> when (params.type) {
                "serie" -> "/series"
                "pelicula" -> "/peliculas"
                "anime" -> "/animes"
                "toon" -> "/genre_series/toons"
                "todos" -> ""
                else -> "/tendencias"
            }
        }

        val url = if (path.startsWith("/?s=")) {
            "$baseUrl/page/$page$path"
        } else {
            "$baseUrl$path/page/$page"
        }

        return when {
            !params.isInverted || params.genre.isNotBlank() || params.platform.isNotBlank() || params.year.isNotBlank() -> url
            path.startsWith("/?s=") -> "$url&orden=asc"
            else -> "$url?orden=asc"
        }
    }

    // ============================= Details ================================
    override val additionalInfoSelector = "#single > div.content > div.wp-content"

    override fun animeDetailsParse(document: Document): SAnime {
        val sheader = document.selectFirst("div.sheader")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            sheader.selectFirst("div.poster > img")!!.let {
                thumbnail_url = it.getImageUrl()
                title = it.attr("alt").ifEmpty {
                    sheader.selectFirst("div.data > h1")!!.text()
                }
            }

            genre = sheader.select("div.data > div.sgeneros > a")
                .eachText()
                .joinToString()

            document.selectFirst(additionalInfoSelector)?.let { info ->
                description = buildString {
                    append(document.getDescription())
                    additionalInfoItems.forEach {
                        info.getInfo(it)?.let(::append)
                    }
                }
            }
        }
    }

    // ============================= Serialization ===========================
    @Serializable
    data class Item(
        val file_id: Int,
        val video_language: String,
        val sortedEmbeds: List<Embed>,
    )

    @Serializable
    data class Embed(
        val servername: String,
        val link: String? = null,
        val type: String,
        val download: String? = null,
    )

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen) // Quality preference

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        val langPref = ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = PREF_LANG_TITLE
            entries = PREF_LANG_ENTRIES
            entryValues = PREF_LANG_VALUES
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
        }
        screen.addPreference(langPref)
    }

    // ============================= Utilities ==============================

    private val dateFormat = SimpleDateFormat("MMM. dd, yyyy", Locale.ENGLISH)

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(prefQualityKey, prefQualityDefault)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality.substringBefore("p")) },
            ),
        ).reversed().preferFirst { it.videoTitle.contains(lang) && it.videoTitle.contains(server, true) }
    }

    override val prefQualityValues = arrayOf("480p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues

    companion object {
        private const val EMBEDDED_PLAYER_ATTR = "data-embedded-player"
        private val IFRAME_SRC_REGEX = """<iframe[^>]+src=['"]([^'"]+)""".toRegex()
        private val DATA_LINK_REGEX = """dataLink\s*=\s*([^;]+);""".toRegex(RegexOption.DOT_MATCHES_ALL)
        private const val AES_KEY = "Ak7qrvvH4WKYxV2OgaeHAEg2a5eh16vE"
        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_TITLE = "Preferred language"
        private const val PREF_LANG_DEFAULT = "[LAT]"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "StreamWish"
        private val SERVER_LIST = arrayOf("StreamWish", "Uqload", "VidGuard", "Dood", "StreamHideVid", "Voe, VidHide, Luluvdo, VidHidePro, VidHidePlus")
        private val PREF_LANG_ENTRIES = arrayOf("[LAT]", "[SUB]", "[CAST]")
        private val PREF_LANG_VALUES = arrayOf("[LAT]", "[SUB]", "[CAST]")
    }
}
