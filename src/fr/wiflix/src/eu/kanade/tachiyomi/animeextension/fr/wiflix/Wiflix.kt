package eu.kanade.tachiyomi.animeextension.fr.wiflix

import android.util.Base64
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamdavextractor.StreamDavExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.vidoextractor.VidoExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import eu.kanade.tachiyomi.animeextension.fr.wiflix.extractors.VidaraExtractor
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.datalifeengine.DataLifeEngine
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document

/**
 * Domain list: https://wiflix-news.site | https://ww1.wiflix-adresses.fun
 */
@Source
abstract class Wiflix : DataLifeEngine() {
    override val categories = arrayOf(
        Pair("<Sélectionner>", ""),
        Pair("Séries", "/serie-en-streaming/"),
        Pair("Films", "/film-en-streaming/"),
    )

    override val genres = arrayOf(
        Pair("<Sélectionner>", ""),
        Pair("Action", "/film-en-streaming/action/"),
        Pair("Animation", "/film-en-streaming/animation/"),
        Pair("Arts Martiaux", "/film-en-streaming/arts-martiaux/"),
        Pair("Aventure", "/film-en-streaming/aventure/"),
        Pair("Biopic", "/film-en-streaming/biopic/"),
        Pair("Comédie", "/film-en-streaming/comedie/"),
        Pair("Comédie Dramatique", "/film-en-streaming/comedie-dramatique/"),
        Pair("Épouvante Horreur", "/film-en-streaming/horreur/"),
        Pair("Drame", "/film-en-streaming/drame/"),
        Pair("Documentaire", "/film-en-streaming/documentaire/"),
        Pair("Espionnage", "/film-en-streaming/espionnage/"),
        Pair("Famille", "/film-en-streaming/famille/"),
        Pair("Fantastique", "/film-en-streaming/fantastique/"),
        Pair("Guerre", "/film-en-streaming/guerre/"),
        Pair("Historique", "/film-en-streaming/historique/"),
        Pair("Musical", "/film-en-streaming/musical/"),
        Pair("Policier", "/film-en-streaming/policier/"),
        Pair("Romance", "/film-en-streaming/romance/"),
        Pair("Science-Fiction", "/film-en-streaming/science-fiction/"),
        Pair("Spectacles", "/film-en-streaming/spectacles/"),
        Pair("Thriller", "/film-en-streaming/thriller/"),
        Pair("Western", "/film-en-streaming/western/"),
    )

    // ============================== Popular ===============================

    override fun popularAnimeUrl(page: Int): String = "$baseUrl/serie-en-streaming/page/$page/"

    // No #dle-content wrapper; search pages also list recommendations outside div.full-wrap
    override fun popularAnimeSelector(): String = "div.full-wrap > div.mov"

    // ============================== Episodes ==============================

    /**
     * The player links only give their embed urls as `data-v` tokens. A series lists each episode as a
     * `div.ep<number>vs` (VOSTFR) or `div.ep<number>vf` (VF) of links; a film has one block of VF
     * links with a nested block of VOSTFR ones. [SEpisode.url] is the page and the key of its links,
     * so the tokens are read from the page again when the episode is played.
     */
    override fun episodeListParse(document: Document): List<SEpisode> {
        val path = document.location().toHttpUrl().encodedPath
        if (document.selectFirst(FILM_LINKS) != null) {
            return listOf(FILM_VOSTFR, FILM_VF)
                .filter { document.selectFirst(linksSelector(it)) != null }
                .map { key ->
                    SEpisode.create().apply {
                        episode_number = 1F
                        name = "Film"
                        scanlator = if (key == FILM_VF) "VF" else "VOSTFR"
                        url = "$path#$key"
                    }
                }
        }
        return document.select(".hostsblock div:has(a[data-v])").mapNotNull { element ->
            val episodeClass = element.classNames().firstOrNull { EPISODE_CLASS_REGEX.matches(it) } ?: return@mapNotNull null
            SEpisode.create().apply {
                episode_number = episodeClass.filter(Char::isDigit).toFloat()
                name = "Episode ${episode_number.toInt()}"
                scanlator = if (episodeClass.endsWith("vf")) "VF" else "VOSTFR"
                url = "$path#$episodeClass"
            }
        }.sort()
    }

    override fun getEpisodeUrl(episode: SEpisode): String = if (episode.url.startsWith("/")) {
        baseUrl + episode.url.substringBefore("#")
    } else {
        super.getEpisodeUrl(episode)
    }

    // ============================ Video Links =============================

    /**
     * Resolves the episode's player tokens into embed urls. A film's links also name their server, as
     * base64 in `span[data-n]`; it's kept as the url fragment, since the hosts of some servers rotate.
     */
    override suspend fun embedUrls(episode: SEpisode): List<String> {
        // Episodes stored before the player tokens are a list of embed urls
        if (!episode.url.startsWith("/")) return super.embedUrls(episode)

        val document = client.get(baseUrl + episode.url.substringBefore("#")).use { it.asJsoup() }
        return document.select(linksSelector(episode.url.substringAfter("#")))
            .parallelCatchingMapNotNull { link ->
                val url = resolvePlayerToken(link.attr("data-v")) ?: return@parallelCatchingMapNotNull null
                val name = link.selectFirst("span[data-n]")?.attr("data-n")
                    ?.let { runCatching { String(Base64.decode(it, Base64.DEFAULT)).lowercase() }.getOrNull() }
                if (name.isNullOrBlank()) url else "$url#$name"
            }
    }

    private fun linksSelector(key: String): String = when (key) {
        FILM_VF -> "$FILM_LINKS > a[data-v]"
        FILM_VOSTFR -> "$FILM_LINKS div.vostfr-links a[data-v]"
        else -> ".hostsblock div.$key a[data-v]"
    }

    private suspend fun resolvePlayerToken(token: String): String? {
        val body = FormBody.Builder()
            .add("v", token)
            .add("k", "")
            .add("b", "1")
            .build()
        return client.post("$baseUrl/ajax_player.php", body).parseAs<PlayerDto>().u
    }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val vidoExtractor by lazy { VidoExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vudeoExtractor by lazy { VudeoExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val streamDavExtractor by lazy { StreamDavExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }

    /** A server whose extractor gets the embed url without the server name fragment. */
    private fun server(vararg keywords: String, videosFromUrl: suspend (String) -> List<Video>) = Server(*keywords) { videosFromUrl(it.substringBefore("#")) }

    // Keywords starting with "#" match a film link's server name
    override val servers = listOf(
        server("vidara") { vidaraExtractor.videosFromUrl(it, "Vidara - ") },
        server("#voe", "voe.sx", "allisonargueworker") { voeExtractor.videosFromUrl(it) },
        server("#ddstream", "dood", "playmogo") { doodExtractor.videosFromUrl(it) },
        server("uqload") { uqloadExtractor.videosFromUrl(it) },
        server("#vmoly", "vidmoly") { vidMolyExtractor.videosFromUrl(it) },
        server("#filelions", "filelions", "morencius", "streamvid.net") { vidHideExtractor.videosFromUrl(it) },
        server("#swish", "streamwish", "hanerix") { streamWishExtractor.videosFromUrl(it, "StreamWish") },
        server("mixdrop", "miixdrop", "mxdrop") { mixDropExtractor.videosFromUrl(it) },
        server("vido.lol") { vidoExtractor.videosFromUrl(it) },
        server("vudeo.co") { vudeoExtractor.videosFromUrl(it) },
        server("upstream.to") { upstreamExtractor.videosFromUrl(it) },
        server("streamdav.com") { streamDavExtractor.videosFromUrl(it) },
    )

    @Serializable
    private class PlayerDto(val u: String? = null)

    companion object {
        private const val FILM_LINKS = "div.tabs-sel.linkstab"
        private const val FILM_VF = "film-vf"
        private const val FILM_VOSTFR = "film-vostfr"
        private val EPISODE_CLASS_REGEX = Regex("""ep\d+v[sf]""")
    }
}
