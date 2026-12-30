package eu.kanade.tachiyomi.animeextension.pt.smartanimes

import eu.kanade.tachiyomi.animeextension.pt.smartanimes.extractors.SmartAnimesExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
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

    // ============================ Latest ==================================
    override fun latestUpdatesUrl(page: Int) = "$animeListUrl/?page=$page&order=update&status=ongoing"

    // ============================ Video Links =============================
    override fun videoListSelector() = ".dlbox li:not(.head)"

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        return hosterListParse(document).parallelCatchingMapNotNull { hoster ->
            val videos = fetchVideoList(hoster).takeIf(List<Video>::isNotEmpty)
                ?: return@parallelCatchingMapNotNull null

            hoster to videos
        }.groupBy { (hoster, _) -> hoster.hosterName } // Groups hosters with the same name and merges their video lists.
            .map { (name, group) ->
                Hoster(
                    hosterUrl = group.first().first.hosterUrl,
                    hosterName = name,
                    videoList = group.flatMap { (_, videos) -> videos },
                    internalData = group.first().first.internalData,
                )
            }
    }

    override fun hosterListParse(document: Document): List<Hoster> = document.select(videoListSelector()).mapNotNull { element ->
        val name = element.selectFirst(".q")?.text() ?: return@mapNotNull null
        val quality = element.selectFirst(".w")?.text() ?: return@mapNotNull null
        val url = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null
        Hoster(
            hosterUrl = url,
            hosterName = name,
            internalData = quality,
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = getVideoList(hoster.hosterUrl, hoster.internalData)
    private val smartanimesExtractor by lazy { SmartAnimesExtractor(client, headers) }
    override suspend fun getVideoList(url: String, name: String): List<Video> = when {
        "gate/go" in url -> smartanimesExtractor.videosFromUrl(url, name)
        else -> emptyList()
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
