package eu.kanade.tachiyomi.animeextension.fr.wiflix

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.streamdavextractor.StreamDavExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidoextractor.VidoExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.datalifeengine.DataLifeEngine
import keiyoushi.annotation.Source
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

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

    override fun episodeListParse(document: Document): List<SEpisode> = document.select(".hostsblock div:has(a[href*=https])")
        .map(::episodeFromElement)
        .sort()

    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        episode_number = element.className().filter { it.isDigit() }.toFloat()
        name = "Episode ${episode_number.toInt()}"
        scanlator = if (element.className().contains("vf")) "VF" else "VOSTFR"
        url = element.select("a").joinToString(",") { it.attr("href").removePrefix("/vd.php?u=") }
    }

    // ============================ Video Links =============================
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val vidoExtractor by lazy { VidoExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vudeoExtractor by lazy { VudeoExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val streamDavExtractor by lazy { StreamDavExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    override val servers = listOf(
        Server("doods.pro") { doodExtractor.videosFromUrl(it) },
        Server("vido.lol") { vidoExtractor.videosFromUrl(it) },
        Server("uqload.co") { uqloadExtractor.videosFromUrl(it) },
        Server("vudeo.co") { vudeoExtractor.videosFromUrl(it) },
        Server("streamvid.net") { vidHideExtractor.videosFromUrl(it) },
        Server("upstream.to") { upstreamExtractor.videosFromUrl(it) },
        Server("streamdav.com") { streamDavExtractor.videosFromUrl(it) },
        Server("voe.sx") { voeExtractor.videosFromUrl(it) },
    )
}
