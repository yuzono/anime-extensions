package eu.kanade.tachiyomi.animeextension.fr.hds

import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Hds : DooPlay() {

    // ============================== Popular ===============================
    override fun popularAnimeUrl(page: Int) = "$baseUrl/tendance/page/$page/"

    override fun popularAnimeSelector() = latestUpdatesSelector()

    override fun popularAnimeNextPageSelector() = "#nextpagination"

    // =============================== Latest ===============================
    override val supportsLatest = false

    // =============================== Search ===============================
    override fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    // ============================== Filters ===============================
    override fun genresListSelector() = ".genres.scrolling li a"

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document) = super.animeDetailsParse(document).apply {
        if (document.select(".dt-breadcrumb li:nth-child(2)").text() == "Films") {
            status = SAnime.COMPLETED
        }
    }

    // ============================ Video Links =============================
    @Serializable
    private class VideoLinkDto(@SerialName("embed_url") val url: String)

    private val fileMoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }

    override val playerOptionSelector = "#playeroptions li:not(#player-option-trailer)"

    override suspend fun getPlayerUrl(player: Element): String {
        val post = player.attr("data-post")
        val nume = player.attr("data-nume")
        val type = player.attr("data-type")
        val securedUrl = client.get("$baseUrl/wp-json/dooplayer/v2/$post/$type/$nume", CacheControl.FORCE_NETWORK)
            .parseAs<VideoLinkDto>().url
        return client.get(securedUrl, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.request.url.toString() }
    }

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val playerUrl = getPlayerUrl(player)
        return when {
            playerUrl.contains("sentinel") -> fileMoonExtractor.videosFromUrl(playerUrl)
            // hdsplay2 serves a Byse player, which FilemoonExtractor handles
            playerUrl.contains("hdsplay") -> vidHideExtractor.videosFromUrl(playerUrl)
                .ifEmpty { fileMoonExtractor.videosFromUrl(playerUrl, "Hdsplay - ") }
            else -> emptyList()
        }
    }
}
