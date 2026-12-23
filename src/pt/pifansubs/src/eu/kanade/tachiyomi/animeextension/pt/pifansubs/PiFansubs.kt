package eu.kanade.tachiyomi.animeextension.pt.pifansubs

import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animeextension.pt.pifansubs.extractors.BlembedExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class PiFansubs : DooPlay() {

    override fun headersBuilder() = super.headersBuilder()
        .add("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")

    override val prefQualityValues = arrayOf("360p", "480p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues

    // ============================== Popular ===============================
    override fun popularAnimeSelector(): String = "div#featured-titles div.poster"

    // ============================ Video Links =============================
    override val playerOptionSelector = "div.source-box:not(#source-player-trailer) iframe"

    override fun playerName(player: Element): String = embedUrl(player).toHttpUrlOrNull()?.host.orEmpty()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> = getPlayerVideos(embedUrl(player))

    private fun embedUrl(player: Element): String = player.attr("data-src").ifEmpty { player.attr("src") }.let {
        when {
            !it.startsWith("http") -> "https:" + it
            else -> it
        }
    }

    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val blembedExtractor by lazy { BlembedExtractor(client, headers) }

    private suspend fun getPlayerVideos(url: String): List<Video> = when {
        "https://vidhide" in url -> vidHideExtractor.videosFromUrl(url)
        "https://blembed" in url -> blembedExtractor.videosFromUrl(url)
        else -> emptyList<Video>()
    }

    // =========================== Anime Details ============================
    override fun Document.getDescription(): String = select("$additionalInfoSelector p")
        .eachText()
        .joinToString("\n\n") + "\n"

    // =============================== Latest ===============================
    override fun latestUpdatesUrl(page: Int) = "$baseUrl/episodios/page/$page"
}
