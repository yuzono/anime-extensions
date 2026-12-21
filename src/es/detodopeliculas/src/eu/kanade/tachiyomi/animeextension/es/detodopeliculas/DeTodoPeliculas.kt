package eu.kanade.tachiyomi.animeextension.es.detodopeliculas

import android.net.Uri
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.FormBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

@Source
abstract class DeTodoPeliculas : DooPlay() {
// ============================== Popular ===============================
    override fun popularAnimeUrl(page: Int) = "$baseUrl/novedades/page/$page"

    override fun popularAnimeSelector() = latestUpdatesSelector()

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    override fun latestUpdatesUrl(page: Int) = "$baseUrl/peliculas-de-estreno/page/$page"

    override val episodeMovieText = "Película"

    override val episodeSeasonPrefix = "Temporada"
    override val prefQualityTitle = "Calidad preferida"

    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

// ============================ Video Links =============================
    override val playerOptionSelector = "ul#playeroptionsul li"

    override fun playerName(player: Element): String = "${playerLang(player)} ${player.selectFirst("span.title")?.text().orEmpty()}".trim()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player, pageUrl) ?: return emptyList()
        return extractVideos(url, playerLang(player), pageUrl)
    }

    private fun playerLang(player: Element): String {
        val flagSrc = sequenceOf(
            player.selectFirst("span.flag img")?.attr("data-lazy-src"),
            player.selectFirst("span.flag img")?.attr("src"),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

        return when {
            "sub" in flagSrc.lowercase() -> "[SUB]"
            "cas" in flagSrc.lowercase() -> "[CAST]"
            "lat" in flagSrc.lowercase() -> "[LAT]"
            else -> "UNKNOWN"
        }
    }

    private suspend fun extractVideos(url: String, lang: String, referer: String, depth: Int = 0): List<Video> {
        if (depth >= 3) return emptyList()

        val normalized = normalizeUrl(url)
        // url log

        if (normalized.startsWith("$baseUrl/player")) {
            val decodedUrl = Uri.parse(normalized).getQueryParameter("id")
                ?.let { decodeBase64Url(it) ?: it }
                ?.let(::normalizeUrl)
                ?.takeIf { it.isNotBlank() }

            if (decodedUrl != null && decodedUrl != normalized) {
                return extractVideos(decodedUrl, lang, normalized, depth + 1)
            }
        }

        if (normalized.contains("trembed")) {
            val embedHeaders = headers.newBuilder()
                .add("Referer", referer)
                .add("Origin", baseUrl)
                .build()

            val embedBody = client.get(normalized, embedHeaders, CacheControl.FORCE_NETWORK)
                .useAsJsoup()

            val iframeUrl = embedBody
                .selectFirst("iframe[src], iframe[data-src], iframe[data-lazy-src]")
                ?.let { element: Element ->
                    sequenceOf("src", "data-src", "data-lazy-src")
                        .map(element::attr)
                        .firstOrNull { it.isNotBlank() }
                }
                ?.let(::normalizeUrl)
                ?.takeIf { it.isNotBlank() }
                ?: return emptyList()

            return extractVideos(iframeUrl, lang, referer, depth + 1)
        }

        val vidHideDomains = listOf("vidhide", "vidhidepro", "luluvdo", "vidhideplus")

        return vidHideDomains.firstOrNull { normalized.contains(it, ignoreCase = true) }
            ?.let { domain ->
                vidHideExtractor.videosFromUrl(
                    normalized,
                    videoNameGen = { "$lang - ${domain.uppercase()} : $it" },
                )
            }
            ?: when {
                "uqload" in normalized -> uqloadExtractor.videosFromUrl(normalized, "$lang - ")
                listOf("streamwish", "strwish", "wishembed").any { normalized.contains(it) } -> streamWishExtractor.videosFromUrl(normalized, "$lang - StreamWish")
                listOf("vidguard", "listeamed", "guard", "listeam").any { normalized.contains(it) } -> vidGuardExtractor.videosFromUrl(normalized, "$lang - ")
                "voe" in normalized -> voeExtractor.videosFromUrl(normalized, "$lang - ")
                else -> emptyList()
            }
    }

    private suspend fun getPlayerUrl(player: Element, referer: String): String? {
        val directCandidate = sequenceOf(
            player.attr("data-option"),
            player.attr("data-player"),
            player.attr("data-src"),
            player.attr("data-url"),
            player.attr("data-video"),
            player.selectFirst("a[href]")?.attr("href"),
        ).firstOrNull { !it.isNullOrBlank() }

        if (!directCandidate.isNullOrBlank()) {
            return normalizeUrl(directCandidate)
        }

        val post = player.attr("data-post")
        val nume = player.attr("data-nume")
        val type = player.attr("data-type").ifBlank { "movie" }

        if (post.isBlank() || nume.isBlank()) return null

        val ajaxHeaders = headers.newBuilder()
            .add("Referer", referer)
            .add("Origin", baseUrl)
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", post)
            .add("nume", nume)
            .add("type", type)
            .build()

        val responseBody = client.post("$baseUrl/wp-admin/admin-ajax.php", ajaxHeaders, body)
            .bodyString()
        val jsoupBody = Jsoup.parse(responseBody)

        if (responseBody.isBlank()) return null

        val embedByRegex = embedUrlRegex.find(responseBody)?.groupValues?.getOrNull(1)
            ?.replace("\\/", "/")
            ?.let(::normalizeUrl)
            ?.takeIf { it.isNotBlank() }
        if (embedByRegex != null) return embedByRegex

        val iframe = jsoupBody.selectFirst("iframe[src], iframe[data-src], iframe[data-lazy-src]")
            ?.let { element: Element ->
                sequenceOf("src", "data-src", "data-lazy-src")
                    .map(element::attr)
                    .firstOrNull { it.isNotBlank() }
            }
            ?.let(::normalizeUrl)
            ?.takeIf { it.isNotBlank() }
        if (iframe != null) return iframe

        val source = jsoupBody.selectFirst("source[src]")?.attr("src")
            ?.let(::normalizeUrl)
            ?.takeIf { it.isNotBlank() }

        return source
    }

    private fun normalizeUrl(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> trimmed
        }
    }

    private val embedUrlRegex = Regex("\"embed_url\"\\s*:\\s*\"([^\"]+)\"")

    private fun decodeBase64Url(data: String): String? = runCatching {
        val sanitized = data
            .replace('-', '+')
            .replace('_', '/')
            .let { str ->
                val padding = str.length % 4
                if (padding == 0) str else str + "=".repeat(4 - padding)
            }
        String(Base64.decode(sanitized, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()

// ============================== Filters ===============================
    override val fetchGenres = false

    override fun getFilterList() = DeTodoPeliculasFilters.FILTER_LIST

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val params = DeTodoPeliculasFilters.getSearchParameters(filters)
        val path = when {
            params.genre.isNotBlank() -> {
                if (params.genre in listOf("peliculas-de-estreno", "novedades", "peliculas-recomendadas", "peliculas")) {
                    "/${params.genre}"
                } else {
                    "/genero/${params.genre}"
                }
            }

            query.isNotBlank() -> "/?s=${URLEncoder.encode(query, "UTF-8")}"

            else -> ""
        }

        val url = if (path.startsWith("/?s=")) {
            "$baseUrl/page/$page$path"
        } else {
            "$baseUrl$path/page/$page"
        }

        return when {
            !params.isInverted || params.genre.isNotBlank() -> url
            path.startsWith("/?s=") -> "$url&orden=asc"
            else -> "$url?orden=asc"
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen) // Quality preference

        val langPref = ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = PREF_LANG_TITLE
            entries = PREF_LANG_ENTRIES
            entryValues = PREF_LANG_VALUES
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
        }
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
        screen.addPreference(langPref)
    }

// ============================= Utilities ==============================
    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val lang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(lang) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(prefQualityKey, prefQualityDefault)!!
        val lang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
            ),
        ).reversed().preferFirst { it.videoTitle.contains(lang) && it.videoTitle.contains(server, true) }
    }

    override val prefQualityValues = arrayOf("480p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues

    companion object {
        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_TITLE = "Preferred language"
        private const val PREF_LANG_DEFAULT = "[LAT]"
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Uqload"
        private val PREF_LANG_ENTRIES = arrayOf("[LAT]", "[SUB]", "[CAST]")
        private val PREF_LANG_VALUES = arrayOf("[LAT]", "[SUB]", "[CAST]")
        private val SERVER_LIST = arrayOf("StreamWish", "Uqload", "VidGuard", "StreamHideVid", "Voe")
    }
}
