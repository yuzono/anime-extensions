package eu.kanade.tachiyomi.animeextension.fr.frenchanime

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.sibnetextractor.SibnetExtractor
import aniyomi.lib.streamhubextractor.StreamHubExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.vidoextractor.VidoExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.datalifeengine.DataLifeEngine
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element

@Source
abstract class FrenchAnime : DataLifeEngine() {

    override val categories = arrayOf(
        Pair("<Sélectionner>", ""),
        Pair("Animes VF", "/animes-vf/"),
        Pair("Animes VOSTFR", "/animes-vostfr/"),
        Pair("Films VF et VOSTFR", "/films-vf-vostfr/"),
    )

    override val genres = arrayOf(
        Pair("<Sélectionner>", ""),
        Pair("Action", "/genre/action/"),
        Pair("Aventure", "/genre/aventure/"),
        Pair("Arts martiaux", "/genre/arts-martiaux/"),
        Pair("Combat", "/genre/combat/"),
        Pair("Comédie", "/genre/comedie/"),
        Pair("Drame", "/genre/drame/"),
        Pair("Epouvante", "/genre/epouvante/"),
        Pair("Fantastique", "/genre/fantastique/"),
        Pair("Fantasy", "/genre/fantasy/"),
        Pair("Mystère", "/genre/mystere/"),
        Pair("Romance", "/genre/romance/"),
        Pair("Shonen", "/genre/shonen/"),
        Pair("Surnaturel", "/genre/surnaturel/"),
        Pair("Sci-Fi", "/genre/sci-fi/"),
        Pair("School life", "/genre/school-life/"),
        Pair("Ninja", "/genre/ninja/"),
        Pair("Seinen", "/genre/seinen/"),
        Pair("Horreur", "/genre/horreur/"),
        Pair("Tranche de vie", "/genre/tranchedevie/"),
        Pair("Psychologique", "/genre/psychologique/"),
    )

    // ============================== Popular ===============================

    override fun popularRequest(page: Int): Request = GET("$baseUrl/animes-vostfr/page/$page/")

    // ============================== Episodes ==============================

    override fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()

        val epsData = document.selectFirst("div.eps")?.text() ?: return emptyList()
        epsData.split(" ").filter { it.isNotBlank() }.forEach {
            val data = it.split("!", limit = 2)
            val episode = SEpisode.create()
            episode.episode_number = data[0].toFloatOrNull() ?: 0F
            episode.name = "Episode ${data[0]}"
            episode.url = data[1]
            episodeList.add(episode)
        }

        return episodeList.reversed()
    }

    override fun episodeListSelector(): String = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element): SEpisode = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val upstreamExtractor by lazy { UpstreamExtractor(client) }
    private val vudeoExtractor by lazy { VudeoExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val vidoExtractor by lazy { VidoExtractor(client) }
    private val sibnetExtractor by lazy { SibnetExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamHubExtractor by lazy { StreamHubExtractor(client) }
    private val vidmolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = episode.url.split(",").filter { it.isNotBlank() }.map { url ->
        Hoster(hosterUrl = url, hosterName = serverName(url))
    }

    private fun serverName(url: String): String = when {
        "dood" in url || "d0000d" in url -> "Dood"
        "upstream" in url -> "Upstream"
        "vudeo" in url -> "Vudeo"
        "uqload" in url -> "Uqload"
        "guccihide" in url || "streamhide" in url || "streamvid" in url -> "StreamHide"
        "vido" in url -> "Vido"
        "sibnet" in url -> "Sibnet"
        "ok.ru" in url -> "Okru"
        "streamhub.gg" in url -> "StreamHub"
        "vidmoly" in url -> "VidMoly"
        "voe.sx" in url -> "Voe"
        else -> "Player"
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when {
            "dood" in url || "d0000d" in url -> doodExtractor.videosFromUrl(url)
            "upstream" in url -> upstreamExtractor.videosFromUrl(url)
            "vudeo" in url -> vudeoExtractor.videosFromUrl(url)
            "uqload" in url -> uqloadExtractor.videosFromUrl(url)
            "guccihide" in url || "streamhide" in url || "streamvid" in url -> vidHideExtractor.videosFromUrl(url)
            "vido" in url -> vidoExtractor.videosFromUrl(url)
            "sibnet" in url -> sibnetExtractor.videosFromUrl(url)
            "ok.ru" in url -> okruExtractor.videosFromUrl(url)
            "streamhub.gg" in url -> streamHubExtractor.videosFromUrl(url)
            "vidmoly" in url -> vidmolyExtractor.videosFromUrl(url)
            "voe.sx" in url -> voeExtractor.videosFromUrl(url)
            else -> emptyList()
        }
    }
}
