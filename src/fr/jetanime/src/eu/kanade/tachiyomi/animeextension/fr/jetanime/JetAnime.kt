package eu.kanade.tachiyomi.animeextension.fr.jetanime

import eu.kanade.tachiyomi.animeextension.fr.jetanime.extractors.HdsplayExtractor
import eu.kanade.tachiyomi.animeextension.fr.jetanime.extractors.SentinelExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.bodyString
import okhttp3.CacheControl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class JetAnime : DooPlay() {

    // ============================== Popular ===============================

    override fun popularAnimeSelector(): String = "aside#dtw_content_views-2 div.dtw_content > article"

    override fun popularAnimeNextPageSelector() = null

    // =============================== Latest ===============================

    override fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        val img = element.selectFirst("img")!!
        val url = element.selectFirst("a")?.attr("href") ?: element.attr("href")
        val slug = url.substringAfter("/episodes/")
        setUrlWithoutDomain("/serie/${slug.substringBeforeLast("-episode").substringBeforeLast("-saison")}")
        title = img.attr("alt")
        thumbnail_url = img.getImageUrl()
    }

    override fun latestUpdatesNextPageSelector(): String = "div.pagination > span.current + a"

    // =============================== Search ===============================

    override fun searchAnimeParse(document: Document): AnimesPage {
        val url = document.location()

        val animeList = when {
            "/?s=" in url -> { // Search by name.
                document.select(searchSelector())
                    .map(::searchAnimeFromElement)
            }

            "/annee/" in url -> { // Search by year
                document.select(searchYearSelector())
                    .map(::popularAnimeFromElement)
            }

            else -> { // Search by some kind of filter, like genres or popularity.
                document.select(searchAnimeSelector())
                    .map(::popularAnimeFromElement)
            }
        }

        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
        return AnimesPage(animeList, hasNextPage)
    }

    private fun searchSelector() = "div.search-page > div.result-item div.image a"

    private fun searchYearSelector() = "div.content > div.items > article div.poster"

    override fun searchAnimeSelector() = "div#archive-content > article > div.poster"

    // ============================== Filters ===============================

    override val fetchGenres = false

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
        AnimeFilter.Header("Only one filter at a time works"),
        SubPageFilter(),
        YearFilter(),
    )

    private class SubPageFilter :
        UriPartFilter(
            "Sub-page",
            arrayOf(
                Pair("<select>", ""),
                Pair("FILMS Animes", "/films"),
                Pair("SERIES Animes", "/serie"),

            ),
        )

    private class YearFilter :
        UriPartFilter(
            "Year",
            arrayOf(
                Pair("<select>", ""),
                Pair("2024", "/annee/2024"),
                Pair("2023", "/annee/2023"),
                Pair("2022", "/annee/2022"),
                Pair("2021", "/annee/2021"),
                Pair("2020", "/annee/2020"),
                Pair("2019", "/annee/2019"),
                Pair("2018", "/annee/2018"),
                Pair("2017", "/annee/2017"),
                Pair("2016", "/annee/2016"),
                Pair("2015", "/annee/2015"),
                Pair("2014", "/annee/2014"),
                Pair("2013", "/annee/2013"),
                Pair("2012", "/annee/2012"),
                Pair("2011", "/annee/2011"),
                Pair("2010", "/annee/2010"),
                Pair("2009", "/annee/2009"),
            ),
        )

    // ============================ Video Links =============================

    private val noRedirects by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    override val playerOptionSelector = "ul#playeroptionsul li:not([data-nume=trailer])"

    override fun playerName(player: Element): String = player.text().trim()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player) ?: return emptyList()
        val redirected = noRedirects.get(url, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.headers["location"] } ?: url

        return getPlayerVideos(redirected, name)
    }

    override suspend fun getPlayerUrl(player: Element): String? {
        val type = player.attr("data-type")
        val id = player.attr("data-post")
        val num = player.attr("data-nume")
        return client.get("$baseUrl/wp-json/dooplayer/v1/post/$id?type=$type&source=$num", CacheControl.FORCE_NETWORK)
            .bodyString()
            .substringAfter("\"embed_url\":\"")
            .substringBefore("\",")
            .replace("\\", "")
            .takeIf(String::isNotBlank)
    }

    private fun getPlayerVideos(url: String, name: String): List<Video> = when {
        url.contains("https://sentinel") -> SentinelExtractor(client).videoFromUrl(url, name)
        url.contains("https://hdsplay") -> HdsplayExtractor(client).videoFromUrl(url, name)
        else -> emptyList()
    }

    // ============================== Settings ==============================

    override val prefQualityValues = arrayOf("1080p", "720p", "480p", "360p", "240p")
    override val prefQualityEntries = prefQualityValues
}
