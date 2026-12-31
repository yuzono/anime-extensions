package eu.kanade.tachiyomi.animeextension.pt.animeito

import eu.kanade.tachiyomi.animeextension.pt.animeito.extractors.AnimeItoExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.model.Related
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeIto : AnimeStream() {

    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p")

    override fun latestUpdatesUrl(page: Int) = "$animeListUrl/?page=$page&order=episode"

    // ============================== Catalog ===============================
    override fun searchAnimeSelector() = "article.catalog-card > a"

    override fun searchAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.selectFirst("h2")!!.text()
        thumbnail_url = element.selectFirst("img")?.getImageUrl()
    }

    override fun searchAnimeNextPageSelector() = "nav.catalog-pagination a.next, nav.catalog-pagination li:has(.current) + li a"

    // ============================== Details ===============================
    override fun animeDetailsParse(document: Document): SAnime = parseNewLayoutDetails(document)

    // ============================== Related ===============================
    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        val related = document.select("div.bixbox div.listupd > article.bs a.tip")
            .map { super.searchAnimeFromElement(it) }
        return if (related.isNotEmpty()) listOf(Related("Recomendados", related)) else emptyList()
    }

    private fun parseNewLayoutDetails(document: Document): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst(animeTitleSelector)!!.text()
        thumbnail_url = document.selectFirst("div.clean-anime-poster img, div.thumb > img")?.getImageUrl()
        genre = document.select("div.genxed a").eachText().joinToString()

        val facts = document.select("dl.clean-anime-facts > div").mapNotNull { fact ->
            val label = fact.selectFirst("dt")?.text() ?: return@mapNotNull null
            val value = fact.selectFirst("dd")?.text()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            label to value
        }
        artist = facts.firstOrNull { it.first.startsWith("Estúd", ignoreCase = true) }?.second
        author = artist

        val statusCandidates = facts.map { it.second } + document.select("div.clean-anime-hero span").eachText()
        status = statusCandidates.map(::parseStatusText).firstOrNull { it != SAnime.UNKNOWN } ?: SAnime.UNKNOWN

        description = buildString {
            document.select(animeDescriptionSelector).lastOrNull()?.text()?.also { append("$it\n\n") }
            document.selectFirst(".clean-anime-rating")?.text()?.trim()
                ?.takeIf(String::isNotBlank)
                ?.also { append("Nota: $it\n") }
            document.selectFirst(".clean-anime-alternative")?.text()
                ?.removePrefix("Títulos alternativos")
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?.also { append("Títulos alternativos: $it\n") }
            document.selectFirst(animeAltNameSelector)?.text()
                ?.takeIf(String::isNotBlank)
                ?.also { append("$animeAltNamePrefix$it\n") }
            facts.forEach { (label, value) -> append("$label: $value\n") }
            document.select("details.clean-anime-details > div > div, details.clean-anime-details dl > div")
                .mapNotNull { el -> el.text().trim().takeIf(String::isNotEmpty) }
                .forEach { append("$it\n") }
        }
    }

    private fun parseStatusText(text: String): Int = when (text.substringBefore("·").trim().lowercase()) {
        "em lançamento", "lançamento", "em andamento", "ongoing" -> SAnime.ONGOING
        "completo", "completed", "finalizado" -> SAnime.COMPLETED
        "hiato", "hiatus" -> SAnime.ON_HIATUS
        "incompleto", "incomplete" -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    // ============================ Video Links =============================

    override fun videoListSelector() = "ul.tabs_videos li"

    // The app loads each server through fetchVideoList, whose extractor may fall back to a WebView
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK)
        .useAsJsoup()
        .let(::hosterListParse)

    override fun getHosterData(element: Element): String = element.attr("value")

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = getHosterUrl(hoster)
        return getVideoList(url, hoster.hosterName, hoster.hosterUrl)
    }

    private val animeitoExtractor by lazy { AnimeItoExtractor(client, headers) }

    private suspend fun getVideoList(url: String, name: String, episodeUrl: String): List<Video> = when {
        // Embed = googlevideo/blogger MP4; Prime = HLS (.image segments via m3u8server)
        "anidrive.click" in url -> animeitoExtractor.videosFromUrl(url, name, episodeUrl)
        else -> emptyList()
    }
}
