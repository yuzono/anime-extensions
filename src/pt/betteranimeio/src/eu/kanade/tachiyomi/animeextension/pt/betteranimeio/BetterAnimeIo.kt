package eu.kanade.tachiyomi.animeextension.pt.betteranimeio

import eu.kanade.tachiyomi.animeextension.pt.betteranimeio.extractors.BetterAnimeIoExtractor
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class BetterAnimeIo : DooPlay() {
    // ============================== Popular ===============================
    override fun popularAnimeUrl(page: Int) = "$baseUrl/animes"

    // =============================== Latest ===============================
    override fun latestUpdatesSelector() = "div#archive-content > article a"

    override fun latestUpdatesUrl(page: Int) = "$baseUrl/episodios/page/$page"

    override fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        val url = element.attr("href")
        val epNum = element.selectFirst("h3")!!.ownText()
        val animeName = element.selectFirst("p")!!.text()
        setUrlWithoutDomain(url)
        title = "$epNum  -  $animeName"
        thumbnail_url = element.selectFirst(".contentImg")!!.attr("data-thumb")
    }

    // ============================== Search ==============================
    private fun genreAnimeSelector() = ".items.full article div.poster"

    override fun searchAnimeParse(document: Document): AnimesPage {
        val url = document.location()

        val animes = when {
            "/?s=" in url -> { // Search by name.
                document.select(searchAnimeSelector()).map { element ->
                    searchAnimeFromElement(element)
                }
            }

            "/categorias" in url -> {
                document.select(genreAnimeSelector()).map { element ->
                    genreAnimeFromElement(element)
                }
            }

            else -> return AnimesPage(emptyList(), false)
        }

        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun genreAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val url = element.selectFirst("a")!!.attr("href")
        setUrlWithoutDomain(url)
        val img = element.selectFirst("img")!!
        title = img.attr("alt")
        thumbnail_url = img.getImageUrl()
    }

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
        scanlator = "$episodeSeasonPrefix $seasonName"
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

    // ============================ Video Links =============================
    private val betterAnimeIoExtractor by lazy { BetterAnimeIoExtractor(client, headers) }

    override val playerOptionSelector = "ul#playeroptionsul li"

    override suspend fun hosterListParse(document: Document): List<Hoster> = document.select(playerOptionSelector).parallelCatchingFlatMap { player ->
        playerVideoList(player, playerName(player), document.location())
    }.toHosterList()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player)
        if (url.isEmpty()) return emptyList()

        return when {
            "jwplayer?source=" in url || "jwplayer/?source=" in url -> {
                val encodedSource = url.toHttpUrl().queryParameter("source") ?: return emptyList()
                betterAnimeIoExtractor.extractVideosFromApi(encodedSource)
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

    // ============================== Filters ===============================
    override fun genresListUrl() = "$baseUrl/episodios/"

    override fun genresListSelector() = "nav.genres ul.genres li a"

    // ============================= Utilities ==============================
    override val prefQualityValues = arrayOf("360p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues
}
