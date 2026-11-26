package eu.kanade.tachiyomi.animeextension.es.dramadunyam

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

@Source
abstract class DramaDunyam : AniSource() {

    override val supportsLatest = true
    private val siteRoot get() = baseUrl.substringBefore("/es")

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    override fun getFilterList(): AnimeFilterList = DramaDunyamFilters.FILTER_LIST

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing("$baseUrl/explorar/popular?page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = listing("$baseUrl/explorar/nuevo?page=$page")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val section = DramaDunyamFilters.section(filters)
        val platform = DramaDunyamFilters.platform(filters)
        val path = when {
            platform.isNotBlank() -> "/plataforma/${platform.replace(" ", "-")}"
            section == "Nuevo" -> "/explorar/nuevo"
            section == "Ranking" -> "/mejores-dramas-cortos"
            section == "Doblados" -> "/explorar/doblado"
            section == "Popular" -> "/explorar/popular"
            else -> "/explorar/nuevo"
        }
        val url = if (query.isNotBlank()) "$baseUrl/buscar?q=${query.encode()}&page=$page" else "$baseUrl$path?page=$page"
        return listing(url)
    }

    private suspend fun listing(url: String): AnimesPage = client.newCall(GET(url, headers)).awaitSuccess().use { response ->
        val document = response.asJsoup()
        val animes = document.select("a[href*='/serie/']")
            .filter {
                val slug = it.absUrl("href").substringAfter("/serie/").substringBefore('?').trim('/')
                slug.isNotBlank() && '/' !in slug
            }
            .distinctBy { it.absUrl("href") }
            .mapNotNull { link ->
                val href = link.absUrl("href")
                val title = link.attr("title").ifBlank { link.selectFirst("h2, h3, .title")?.text().orEmpty() }.ifBlank { link.text() }.trim()
                if (href.isBlank() || title.isBlank()) return@mapNotNull null
                SAnime.create().apply {
                    setUrlWithoutDomain(href)
                    this.title = title
                    thumbnail_url = link.selectFirst("img")?.let { it.imageUrl() }
                }
            }
        val page = pageNumber(url)
        val hasNext = document.select("a[rel=next], .pagination a.next, a[href*='page=${page + 1}']").isNotEmpty()
        AnimesPage(animes, hasNext)
    }

    override suspend fun fetchAnimeUpdate(anime: SAnime, episodes: List<SEpisode>, fetchDetails: Boolean, fetchEpisodes: Boolean): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val url = absolute(anime.url)
        val document = client.newCall(GET(url, headers)).awaitSuccess().use(Response::asJsoup)
        val resultAnime = if (fetchDetails) {
            anime.apply {
                title = document.selectFirst("h1")?.text()?.trim()?.removePrefix("Ver ")?.ifBlank { null } ?: title
                description = document.selectFirst(".synopsis, .description, [class*=argument], meta[name=description]")?.let { it.attr("content").ifBlank { it.text() } }?.trim()
                thumbnail_url = document.selectFirst(".serie-poster img, .poster img, main img, article img")?.let { it.imageUrl() }
                    ?: document.selectFirst("meta[property=og:image], meta[name=twitter:image]")?.attr("content")?.takeIf(String::isNotBlank)
                    ?: thumbnail_url
                genre = document.select("a[href*='/genero/'], a[href*='/tag/']").joinToString { it.text() }.ifBlank { genre }
                status = if (document.text().contains("Continuará", true)) SAnime.ONGOING else SAnime.COMPLETED
            }
        } else {
            anime
        }

        val resultEpisodes = if (fetchEpisodes) {
            val episodeLinks = document.select("a[href*='/episodio-'], a[href*='/episodio/']").distinctBy { it.absUrl("href").substringBefore('?').trimEnd('/') }
            val slug = anime.url.trimEnd('/')
            val episodeCount = Regex("(?i)(\\d+)\\s+episodios").find(document.text())?.groupValues?.get(1)?.toIntOrNull() ?: episodeLinks.size
            if (episodeCount > episodeLinks.size && episodeLinks.size <= 1) {
                (1..episodeCount).map { number ->
                    SEpisode.create().apply {
                        name = "Episodio $number"
                        episode_number = number.toFloat()
                        setUrlWithoutDomain("$siteRoot$slug/episodio-$number")
                    }
                }
            } else {
                episodeLinks.mapIndexedNotNull { index, link ->
                    val href = link.absUrl("href")
                    if (href.isBlank()) return@mapIndexedNotNull null
                    val number = Regex("(?i)episodio[-/](\\d+)").find(href)?.groupValues?.get(1)?.toFloatOrNull()
                        ?: Regex("\\d+").find(link.text())?.value?.toFloatOrNull() ?: (index + 1f)
                    SEpisode.create().apply {
                        setUrlWithoutDomain(href)
                        name = link.text().trim().ifBlank { "Episodio ${number.toInt()}" }
                        episode_number = number
                    }
                }.distinctBy { it.episode_number }.sortedBy { it.episode_number }
            }
        } else {
            episodes
        }
        return SAnimeUpdate(resultAnime, resultEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = absolute(episode.url)
        val document = client.newCall(GET(url, headers)).awaitSuccess().use(Response::asJsoup)
        val urls = linkedSetOf<String>()
        document.select("iframe[src], iframe[data-src], video[src], video source[src], a[href], [data-src], [data-embed]").forEach { element ->
            listOf("src", "data-src", "data-embed", "href").forEach { attribute ->
                element.attr(attribute).takeIf { it.startsWith("http", true) }?.let(urls::add)
            }
        }
        Regex("https?:\\\\?/\\\\?/[^\\\"'\\s<>]+", RegexOption.IGNORE_CASE).findAll(document.html()).forEach {
            urls += it.value.replace("\\/", "/").replace("\\u0026", "&")
        }
        return urls.filter(::isSupportedHost).map { Hoster(hosterUrl = it, hosterName = it.toHttpUrlOrNull()?.host.orEmpty(), internalData = it) }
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
                url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true) -> listOf(Video(videoUrl = url, videoTitle = "DramaDünyam · vertical", headers = headers))
                else -> emptyList()
            }
            ).distinctBy { it.videoUrl }
    }
    private fun isSupportedHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host.orEmpty().lowercase()
        return listOf("voe", "mp4upload", "mega", "transfer.it", "streamwish", "dood", "vidhide", "streamhide", "yourupload").any(host::contains) ||
            url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true)
    }

    private fun absolute(path: String): String {
        if (path.startsWith("http")) return path
        return if (path.startsWith("/es/")) "$siteRoot$path" else "$baseUrl/${path.trimStart('/')}"
    }

    private fun pageNumber(url: String) = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun org.jsoup.nodes.Element.imageUrl(): String = listOf("src", "data-src", "data-lazy-src", "data-original")
        .firstNotNullOfOrNull { key -> absUrl(key).takeIf { it.isNotBlank() } }
        ?: attr("srcset").ifBlank { attr("data-srcset") }.substringBefore(',').substringBefore(' ')

    private fun String.encode() = java.net.URLEncoder.encode(this, "UTF-8")
}
