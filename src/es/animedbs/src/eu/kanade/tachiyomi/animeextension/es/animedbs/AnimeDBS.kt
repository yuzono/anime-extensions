package eu.kanade.tachiyomi.animeextension.es.animedbs

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AnimeDBS : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    override fun getFilterList(): AnimeFilterList = AnimeDBSFilters.FILTER_LIST

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing("$baseUrl/?page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = listing("$baseUrl/anime?order=update&sub=sub&page=$page")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val params = AnimeDBSFilters.params(filters)
        val url = if (query.isBlank()) {
            buildString {
                append("$baseUrl/anime?")
                append(params.entries.joinToString("&") { "${it.key}=${it.value.encode()}" })
                append("&page=$page")
            }
        } else {
            "$baseUrl/?s=${query.encode()}&page=$page"
        }
        return listing(url)
    }

    private suspend fun listing(url: String): AnimesPage = client.newCall(GET(url, headers)).awaitSuccess().use { response ->
        val document = response.asJsoup()
        val animes = document.select(".bsx > a[href*='/anime/'], .ranking-copy h4 a[href*='/anime/'], .hero-copy h2 a[href*='/anime/']")
            .filter { it.absUrl("href").substringAfter("/anime/").trim('/').isNotBlank() && '/' !in it.absUrl("href").substringAfter("/anime/").trim('/') }
            .distinctBy { it.absUrl("href") }
            .mapNotNull { link ->
                val href = link.absUrl("href")
                val title = link.attr("title").ifBlank { link.selectFirst("h2, h3, .title")?.text().orEmpty() }.ifBlank { link.text() }.trim()
                if (href.isBlank() || title.isBlank()) return@mapNotNull null
                SAnime.create().apply {
                    setUrlWithoutDomain(href)
                    this.title = title
                    thumbnail_url = (link.selectFirst("img") ?: link.parent()?.selectFirst("img"))?.let { it.imageUrl() }
                }
            }
        val next = document.select("a[rel=next], .pagination a.next, a[href*='page=${pageNumber(url) + 1}']").isNotEmpty()
        AnimesPage(animes, next)
    }

    override suspend fun fetchAnimeUpdate(anime: SAnime, episodes: List<SEpisode>, fetchDetails: Boolean, fetchEpisodes: Boolean): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val url = if (anime.url.startsWith("http")) anime.url else "$baseUrl/${anime.url.trimStart('/')}"
        val document = client.newCall(GET(url, headers)).awaitSuccess().use(Response::asJsoup)
        val resultAnime = if (fetchDetails) {
            anime.apply {
                title = document.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { title }
                description = document.selectFirst(".description, .synopsis, [itemprop=description]")?.text()?.trim()
                thumbnail_url = document.selectFirst(".poster img, .anime-poster img, img[alt*='Portada']")?.let { it.imageUrl() }
                    ?: document.selectFirst("meta[property=og:image], meta[name=twitter:image]")?.attr("content")?.takeIf(String::isNotBlank)
                    ?: thumbnail_url
                genre = document.select("a[href*='genre'], a[href*='genero']").joinToString { it.text() }.ifBlank { genre }
                status = when {
                    document.text().contains("En emisión", true) -> SAnime.ONGOING
                    document.text().contains("Finalizado", true) -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }
        val resultEpisodes = if (fetchEpisodes) {
            document.select(".eplister li, .episode-list li, .episodes li, a[href*='-episodio-'], a[href*='/episodio/']")
                .distinctBy { element -> (element.selectFirst("a[href]") ?: element).absUrl("href").substringBefore('?').trimEnd('/') }
                .mapIndexedNotNull { index, row ->
                    val link = row.selectFirst("a[href]") ?: row
                    val href = link.absUrl("href")
                    if (href.isBlank()) return@mapIndexedNotNull null
                    val label = row.selectFirst(".epl-num")?.text()?.trim().orEmpty()
                    val title = row.selectFirst(".epl-title")?.text()?.trim().orEmpty().ifBlank { link.attr("title").ifBlank { link.text().trim() } }
                    val number = label.toFloatOrNull() ?: Regex("(?i)(?:episodio|cap[ií]tulo|ep)\\s*(\\d+(?:\\.\\d+)?)").find(title)?.groupValues?.get(1)?.toFloatOrNull() ?: (index + 1f)
                    val date = row.selectFirst(".epl-date, time")?.let { it.attr("datetime").ifBlank { it.text().trim() } }.orEmpty()
                    SEpisode.create().apply {
                        setUrlWithoutDomain(href)
                        name = title.ifBlank { "Episodio ${number.toInt()}" }
                        episode_number = number
                        date_upload = parseEpisodeDate(date)
                    }
                }.distinctBy { it.episode_number }.sortedBy { it.episode_number }
        } else {
            episodes
        }
        return SAnimeUpdate(resultAnime, resultEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = if (episode.url.startsWith("http")) episode.url else "$baseUrl/${episode.url.trimStart('/')}"
        val document = client.newCall(GET(url, headers)).awaitSuccess().use(Response::asJsoup)
        val urls = linkedSetOf<String>()
        document.select("iframe[src], iframe[data-src], video[src], video source[src], a[href], [data-src], [data-embed]").forEach { element ->
            listOf("src", "data-src", "data-embed", "href").forEach { attr -> element.attr(attr).takeIf { it.startsWith("http", true) }?.let(urls::add) }
        }
        Regex("https?:\\\\?/\\\\?/[^\\\"'\\s<>]+", RegexOption.IGNORE_CASE).findAll(document.html()).forEach { urls += it.value.replace("\\/", "/").replace("\\u0026", "&") }
        return urls.filter(::supportedHost).map { Hoster(hosterUrl = it, hosterName = it.toHttpUrlOrNull()?.host.orEmpty(), internalData = it) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData.ifBlank { hoster.hosterUrl }
        return (
            when {
                url.contains("voe", true) -> VoeExtractor(client, headers).videosFromUrl(url)
                url.contains("mp4upload", true) -> Mp4uploadExtractor(client).videosFromUrl(url, headers)
                url.contains("mega.nz", true) || url.contains("mega.co.nz", true) -> MegaExtractor(client, headers).videosFromUrl(url)
                url.contains("transfer.it", true) -> MegaExtractor(client, headers).videosFromTransferUrl(url)
                url.contains("streamwish", true) || url.contains("wish", true) -> StreamWishExtractor(client, headers).videosFromUrl(url)
                url.contains("dood", true) -> DoodExtractor(client).videosFromUrl(url)
                url.contains("vidhide", true) || url.contains("streamhide", true) -> VidHideExtractor(client, headers).videosFromUrl(url)
                url.contains("yourupload", true) -> YourUploadExtractor(client).videoFromUrl(url, headers = headers)
                url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true) -> listOf(Video(videoUrl = url, videoTitle = "AnimeDBS", headers = headers))
                else -> emptyList()
            }
            ).distinctBy { it.videoUrl }
    }
    private fun supportedHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host.orEmpty().lowercase()
        return listOf("voe", "mp4upload", "mega", "transfer.it", "streamwish", "dood", "vidhide", "streamhide", "yourupload").any(host::contains) ||
            url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true)
    }

    private fun pageNumber(url: String) = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun parseEpisodeDate(value: String): Long {
        if (value.isBlank()) return 0L
        val formats = listOf("MMMM d, yyyy", "d MMMM yyyy", "yyyy-MM-dd")
        return formats.firstNotNullOfOrNull { pattern ->
            runCatching { SimpleDateFormat(pattern, Locale.forLanguageTag("es")).parse(value.trim())?.time }.getOrNull()
        } ?: 0L
    }

    private fun org.jsoup.nodes.Element.imageUrl(): String = listOf("src", "data-src", "data-lazy-src", "data-original")
        .firstNotNullOfOrNull { key -> absUrl(key).takeIf { it.isNotBlank() } }
        ?: attr("srcset").ifBlank { attr("data-srcset") }.substringBefore(',').substringBefore(' ')

    private fun String.encode() = java.net.URLEncoder.encode(this, "UTF-8")
}
