package eu.kanade.tachiyomi.animeextension.fr.frenchanime

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.luluextractor.LuluExtractor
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
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.datalifeengine.DataLifeEngine
import eu.kanade.tachiyomi.multisrc.datalifeengine.VidaraExtractor
import keiyoushi.annotation.Source
import org.jsoup.nodes.Document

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

    override fun popularAnimeUrl(page: Int): String = "$baseUrl/animes-vostfr/page/$page/"

    // ============================== Episodes ==============================

    override fun episodeListParse(document: Document): List<SEpisode> {
        val epsData = document.selectFirst("div.eps")?.text() ?: return emptyList()
        return epsData.split(" ").mapNotNull { token ->
            val match = EPISODE_REGEX.matchEntire(token) ?: return@mapNotNull null
            val (label, urls) = match.destructured
            SEpisode.create().apply {
                episode_number = label.toFloatOrNull() ?: 0F
                name = "Episode $label"
                url = urls.split(",").joinToString(",") { if (it.startsWith("//")) "https:$it" else it }
            }
        }.reversed()
    }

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
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }

    override val servers = listOf(
        Server("dood", "d0000d", "vide0") { doodExtractor.videosFromUrl(it) },
        Server("upstream") { upstreamExtractor.videosFromUrl(it) },
        Server("vudeo") { vudeoExtractor.videosFromUrl(it) },
        Server("uqload") { uqloadExtractor.videosFromUrl(it) },
        Server("guccihide", "streamhide", "streamvid") { vidHideExtractor.videosFromUrl(it) },
        Server("vido") { vidoExtractor.videosFromUrl(it) },
        Server("sibnet") { sibnetExtractor.videosFromUrl(it) },
        Server("ok.ru") { okruExtractor.videosFromUrl(it) },
        Server("streamhub.gg") { streamHubExtractor.videosFromUrl(it) },
        Server("vidmoly") { vidmolyExtractor.videosFromUrl(it) },
        Server("voe", "allisonargueworker") { voeExtractor.videosFromUrl(it) },
        Server("vidara") { vidaraExtractor.videosFromUrl(it, "Vidara - ") },
        Server("lulu", "lplaygo", "luplaylu") { luluExtractor.videosFromUrl(it, "") },
    )

    companion object {
        // "<label>!<url>,<url>…"; some entries lack the "!" ("11https://…")
        private val EPISODE_REGEX = Regex("""([^!/:]+?)!?((?:https?:)?//.+)""")
    }
}
