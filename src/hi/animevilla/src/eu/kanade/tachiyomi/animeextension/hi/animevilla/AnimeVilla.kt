package eu.kanade.tachiyomi.animeextension.hi.animevilla

import aniyomi.lib.hubcloudextractor.HubCloudExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * AnimeVilla's own player is obfuscated, so episodes are played from the HubCloud files its
 * download pages list, one per episode and quality.
 */
@Source
abstract class AnimeVilla : AniSource() {

    override val supportsLatest = true

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = advancedSearch(page, "", "meta_value_num", "total_kiranime_views")

    override suspend fun getLatestUpdates(page: Int) = advancedSearch(page, "", "meta_value_num", "kiranime_anime_updated")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != "anime") throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/anime/${url.pathSegments[1]}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        return advancedSearch(page, query.trim(), "date", null)
    }

    private suspend fun advancedSearch(page: Int, query: String, orderBy: String, metaKey: String?): AnimesPage {
        val body = SearchRequestDto(query, query, SingleDto(page, orderBy, metaKey)).toJsonRequestBody()
        val result = client.post("$baseUrl/wp-json/kiranime/v1/anime/advancedsearch?_locale=user&page=$page", headers, body)
            .parseAs<SearchResponseDto>()
        val animes = Jsoup.parseBodyFragment(result.data, baseUrl).select("div.kira-anime").mapNotNull { card ->
            val link = card.parent()?.selectFirst("h3 a[href]") ?: card.selectFirst("a[href*=/anime/]") ?: return@mapNotNull null
            val image = card.selectFirst("img")
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text().ifEmpty { image?.attr("alt").orEmpty() }.ifEmpty { return@mapNotNull null }
                thumbnail_url = image?.absUrl("src")?.ifEmpty { null } ?: image?.absUrl("data-src")
            }
        }
        return AnimesPage(animes, page < result.pages)
    }

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        // The synopsis opens with bold search keywords
        description = document.selectFirst("div[data-synopsis]")?.let { it.ownText().removePrefix("- ").ifEmpty { it.text() } }
            ?.ifEmpty { null }
        genre = document.select("li:has(> span:contains(Genre)) a[href*=/genre/]").joinToString { it.text() }.ifEmpty { null }
        status = when {
            document.select("a[href*=/status/]").any { "ongoing" in it.attr("href") } -> SAnime.ONGOING
            "completed" in document.title().lowercase() -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> = downloadFiles(document)
        .map { it.key }
        .distinct()
        .map { key ->
            SEpisode.create().apply {
                url = "${anime.url}#$key"
                name = key.displayName()
                episode_number = key.substringAfter('e', "1").toFloatOrNull() ?: 1F
            }
        }
        .sortedWith(compareByDescending<SEpisode> { it.url.substringAfter('#').seasonNumber() }.thenByDescending { it.episode_number })

    /**
     * Every file of the download pages: the key is `s<season>e<episode>`, or `movie`.
     * With [strict], a page that fails fails the whole list; otherwise it is skipped.
     */
    private suspend fun downloadFiles(document: Document, strict: Boolean = true): List<DownloadFile> {
        val pages = document.select("div.download-section-item").mapNotNull { item ->
            val label = item.selectFirst(".download-section-item-res")?.text().orEmpty()
            val link = item.selectFirst("a[href]")?.absUrl("href")?.ifEmpty { null } ?: return@mapNotNull null
            label to link
        }
        val read: suspend (Pair<String, String>) -> List<DownloadFile> = { (label, link) ->
            val season = SEASON_REGEX.find(label)?.groupValues?.get(1) ?: "1"
            val quality = QUALITY_REGEX.find(label)?.value ?: label
            client.get(link).useAsJsoup().select("div.card-body div:has(> h5)").mapNotNull { block ->
                val heading = block.selectFirst("h5")!!.text()
                if ("zip" in heading.lowercase()) return@mapNotNull null
                val fileUrl = block.select("a[href]").map { it.absUrl("href") }
                    .firstOrNull(HubCloudExtractor::isHubCloudUrl) ?: return@mapNotNull null
                val episode = EPISODE_REGEX.find(heading)?.groupValues?.get(1)
                DownloadFile(if (episode != null) "s${season}e$episode" else "movie", quality, fileUrl)
            }
        }
        return if (strict) pages.parallelFlatMap { read(it) } else pages.parallelCatchingFlatMap { read(it) }
    }

    private fun String.displayName() = if (this == "movie") "Movie" else "S${seasonNumber()} E${substringAfter('e')}"

    private fun String.seasonNumber() = substringAfter('s', "").substringBefore('e').toIntOrNull() ?: 0

    // ============================ Video Links =============================

    // The files are read again, as the episode only stores which one it is
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val key = episode.url.substringAfter('#')
        val document = client.get(baseUrl + episode.url.substringBefore('#')).useAsJsoup()
        // Each quality is its own page: the ones that load are still offered
        return downloadFiles(document, strict = false).filter { it.key == key }.map { file ->
            Hoster(hosterUrl = file.url, hosterName = file.quality, internalData = file.url)
        }.sortedByDescending { QUALITY_REGEX.find(it.hosterName)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hubCloudExtractor.videosFromUrl(hoster.internalData, "${hoster.hosterName} - ")

    override fun getEpisodeUrl(episode: SEpisode) = baseUrl + episode.url.substringBefore('#')

    private val hubCloudExtractor by lazy { HubCloudExtractor(client, headers) }

    private class DownloadFile(val key: String, val quality: String, val url: String)

    companion object {
        private val SEASON_REGEX = Regex("""(?i)\bS(?:eason\s*)?(\d+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val EPISODE_REGEX = Regex("""(?i)\bEpisode\s*(\d+)\b""")
    }
}
