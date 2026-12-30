package eu.kanade.tachiyomi.animeextension.fr.wiflix

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.streamdavextractor.StreamDavExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidoextractor.VidoExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.datalifeengine.DataLifeEngine
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import okhttp3.Request
import okhttp3.Response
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

    override fun popularRequest(page: Int): Request = GET("$baseUrl/serie-en-streaming/page/$page/")

    // ============================== Episodes ==============================

    override fun episodeListSelector(): String = ".hostsblock div:has(a[href*=https])"

    override fun episodesParse(response: Response): List<SEpisode> = super.episodesParse(response).sort()

    override fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        episode_number = element.className().filter { it.isDigit() }.toFloat()
        name = "Episode ${episode_number.toInt()}"
        scanlator = if (element.className().contains("vf")) "VF" else "VOSTFR"
        url = element.select("a").joinToString(",") { it.attr("href").removePrefix("/vd.php?u=") }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = episode.url.split(",").filter { it.isNotBlank() }.map { url ->
        Hoster(hosterUrl = url, hosterName = serverName(url))
    }

    private fun serverName(url: String): String = when {
        "doods" in url -> "Dood"
        "vido" in url -> "Vido"
        "uqload" in url -> "Uqload"
        "waaw" in url -> "WaaW"
        "vudeo" in url -> "Vudeo"
        "streamvid" in url -> "StreamVid"
        "upstream" in url -> "Upstream"
        "streamdav" in url -> "StreamDav"
        "voe" in url -> "Voe"
        else -> "Player"
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val list = when {
            "doods.pro" in url -> DoodExtractor(client).videosFromUrl(url)
            "vido.lol" in url -> VidoExtractor(client).videosFromUrl(url)
            "uqload.co" in url -> UqloadExtractor(client).videosFromUrl(url)
            "waaw1.tv" in url -> emptyList()
            "vudeo.co" in url -> VudeoExtractor(client).videosFromUrl(url)
            "streamvid.net" in url -> VidHideExtractor(client, headers).videosFromUrl(url)
            "upstream.to" in url -> UpstreamExtractor(client).videosFromUrl(url)
            "streamdav.com" in url -> StreamDavExtractor(client).videosFromUrl(url)
            "voe.sx" in url -> VoeExtractor(client, headers).videosFromUrl(url)
            else -> emptyList()
        }
        if (list.isEmpty()) throw Exception("no player found")
        return list
    }
}
