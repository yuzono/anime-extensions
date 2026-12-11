package eu.kanade.tachiyomi.animeextension.pt.smartanimes

import eu.kanade.tachiyomi.animeextension.pt.smartanimes.extractors.SmartAnimesExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document

@Source
abstract class SmartAnimes : AnimeStream() {
    override fun headersBuilder() = super.headersBuilder().apply {
        add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
        add("Referer", "$baseUrl/")
        add("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
    }

    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p")

    override val animeDescriptionSelector = ".entry-content[itemprop=description]"

    // ============================ Video Links =============================
    override fun videoListSelector() = ".dlbox li:not(.head)"

    override fun hosterListParse(document: Document): List<Hoster> = document.select(videoListSelector()).mapNotNull { element ->
        val name = element.selectFirst(".q")?.text() ?: return@mapNotNull null
        val quality = element.selectFirst(".w")?.text() ?: return@mapNotNull null
        val url = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null
        Hoster(
            hosterUrl = document.location(),
            hosterName = "$name - $quality",
            internalData = url,
        )
    }

    override suspend fun getHosterUrl(hoster: Hoster): String = hoster.internalData

    private val smartanimesExtractor by lazy { SmartAnimesExtractor(client, headers) }

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val host = baseUrl.toHttpUrl().host
        return when {
            host in url -> smartanimesExtractor.videosFromUrl(url, name)
            else -> emptyList()
        }
    }

    // ============================= Utilities ==============================
    override fun parseStatus(statusString: String?): Int = when (statusString?.trim()?.lowercase()) {
        "completo" -> SAnime.COMPLETED
        "em lançamento" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) },
                { REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    companion object {
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }
    }
}
