package eu.kanade.tachiyomi.animeextension.pt.animeplayer

import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimePlayer : DooPlay() {

    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "div#archive-content article div.poster"

    override fun popularAnimeUrl(page: Int) = "$baseUrl/animes/page/$page/"

    override fun popularAnimeNextPageSelector() = "a > i#nextpagination"

    // =============================== Latest ===============================
    override val latestUpdatesPath = "episodios"

    override fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val content = document.selectFirst("div#contenedor > div.data")!!
        document.selectFirst("div.sheader div.poster > img")!!.let {
            thumbnail_url = it.getImageUrl()
            title = it.attr("alt").ifEmpty {
                content.selectFirst("div.data > h1")!!.text()
            }
        }

        genre = content.select("div.sgeneros > a")
            .eachText()
            .joinToString()
    }

    // ============================== Episodes ==============================
    override fun episodeListParse(document: Document) = super.episodeListParse(document).reversed()

    override fun getSeasonEpisodes(season: Element): List<SEpisode> {
        val seasonName = season.selectFirst("span.title")!!.text()
        return season.select(episodeListSelector()).mapNotNull { element ->
            runCatching {
                episodeFromElement(element, seasonName)
            }.onFailure { it.printStackTrace() }.getOrNull()
        }
    }

    override fun episodeFromElement(element: Element, seasonName: String) = SEpisode.create().apply {
        val epNum = element.selectFirst("div.episodiotitle p")!!.text()
            .trim()
            .let(episodeNumberRegex::find)
            ?.groupValues
            ?.last() ?: "0"
        val href = element.selectFirst("a[href]")!!
        episode_number = epNum.toFloatOrNull() ?: 0F
        name = "$seasonName x Episódio $epNum"
        setUrlWithoutDomain(href.absUrl("href"))
    }

    // ============================ Video Links =============================
    override val prefQualityValues = arrayOf("360p", "720p")
    override val prefQualityEntries = prefQualityValues

    override val playerOptionSelector = "div.playex iframe"

    override fun playerName(player: Element): String = player.ownerDocument()
        ?.selectFirst("span.qualityx")
        ?.text()
        ?.substringAfterLast(" ")
        ?: "Default"

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val playerUrl = player.absUrl("src").toHttpUrlOrNull() ?: return emptyList()
        val url = playerUrl.queryParameter("link") ?: playerUrl.toString()
        return getVideosFromURL(url, name)
    }

    private val bloggerExtractor by lazy { BloggerExtractor(client) }

    private suspend fun getVideosFromURL(url: String, quality: String): List<Video> = when {
        "cdn.animeson.com.br" in url -> {
            listOf(
                Video(videoUrl = url, videoTitle = quality, headers = headers),
            )
        }

        "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers)

        else -> emptyList()
    }

    // ============================== Filters ===============================
    override fun genresListSelector() = "ul.genres a"

    // ============================= Utilities ==============================
    override val animeMenuSelector = "div.pag_episodes div.item a[href] i.icon-bars"
}
