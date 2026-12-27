package eu.kanade.tachiyomi.animeextension.pt.betteranimeio

import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.bodyString
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class BetterAnimeIo : DooPlay() {
    private val contentUrl = "$baseUrl/animes"

    private val extractor by lazy { BetterAnimeIoExtractor(client) }

    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "div#featured-titles article.item div.poster"

    override fun popularAnimeUrl(page: Int) = contentUrl

    // =============================== Latest ===============================
    override fun latestUpdatesSelector() = "div#archive-content article.item div.poster"

    override fun latestUpdatesUrl(page: Int) = "$contentUrl/page/$page"

    // ============================== Episodes ==============================
    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.selectFirst("span.se-t")?.text() ?: "1"
        return season.select(episodeListSelector()).mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }
    }

    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val link = element.selectFirst(".episodiotitle a")!!
        val episodeText = link.text()
        val epNum = episodeText.substringBefore(" -").trim()

        episode_number = epNum.toFloatOrNull() ?: 0F
        name = "$episodeSeasonPrefix $seasonName x $epNum"
        setUrlWithoutDomain(link.attr("href"))

        element.selectFirst(".timeAgo[data-time]")?.attr("data-time")?.let { dateStr ->
            date_upload = parseIsoDate(dateStr)
        }
    }

    private fun parseIsoDate(dateStr: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault())
            .parse(dateStr)?.time ?: 0L
    } catch (e: Exception) {
        0L
    }

    // ============================== Filters ===============================
    override fun genresListUrl() = "$baseUrl/episodios/"

    override fun genresListSelector() = "nav.genres ul.genres li a"

    // ============================ Video Links =============================
    override val playerOptionSelector = "ul#playeroptionsul li"

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player)
        if (url.isEmpty()) return emptyList()

        return when {
            "jwplayer?source=" in url || "jwplayer/?source=" in url -> {
                val encodedSource = url.toHttpUrl().queryParameter("source") ?: return emptyList()
                extractor.extractVideosFromApi(encodedSource)
            }
            else -> emptyList()
        }
    }

    override suspend fun getPlayerUrl(player: Element): String {
        val type = player.attr("data-type")
        val id = player.attr("data-post")
        val num = player.attr("data-nume")
        return try {
            client.get("$baseUrl/wp-json/dooplayer/v2/$id/$type/$num", CacheControl.FORCE_NETWORK)
                .bodyString()
                .substringAfter("\"embed_url\":\"")
                .substringBefore("\",")
                .replace("\\", "")
        } catch (_: Exception) {
            ""
        }
    }

    // ============================= Utilities ==============================
    override val prefQualityValues = arrayOf("360p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues
}
