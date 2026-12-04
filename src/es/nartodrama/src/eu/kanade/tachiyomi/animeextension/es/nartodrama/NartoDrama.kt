package eu.kanade.tachiyomi.animeextension.es.nartodrama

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
abstract class NartoDrama : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    override fun getFilterList(): AnimeFilterList = NartoDramaFilters.FILTER_LIST

    override suspend fun getPopularAnime(page: Int): AnimesPage = listing("$baseUrl/featured?lang=es-ES&page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = listing("$baseUrl/?lang=es-ES&page=$page")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val provider = NartoDramaFilters.provider(filters)
        val tag = NartoDramaFilters.tag(filters)
        val section = NartoDramaFilters.section(filters)
        val url = when {
            query.isNotBlank() -> "$baseUrl/search?keyword=${query.encode()}&lang=es-ES&page=$page"
            tag.isNotBlank() -> "$baseUrl/tag/${tag.toSlug()}?lang=es-ES&page=$page"
            provider.isNotBlank() -> "$baseUrl/?lang=es-ES&tab-provider=${provider.toSlug()}&page=$page"
            section == "Destacados" -> "$baseUrl/featured?lang=es-ES&page=$page"
            section == "Más recientes" -> "$baseUrl/?lang=es-ES&page=$page"
            section == "Más populares" -> "$baseUrl/?lang=es-ES&sort=popular&page=$page"
            else -> "$baseUrl/?lang=es-ES&page=$page"
        }
        return listing(url)
    }

    private suspend fun listing(url: String): AnimesPage = client.newCall(GET(url, headers)).awaitSuccess().use { response ->
        val document = response.asJsoup()
        val animeList = document.select("a[href*='/detail/watch/']")
            .filter {
                val path = it.absUrl("href").substringBefore('?').substringAfter("/detail/watch/").trim('/')
                path.isNotBlank() && '/' !in path
            }
            .distinctBy { it.absUrl("href").substringBefore('?').trimEnd('/') }
            .mapNotNull { link ->
                val href = link.absUrl("href").substringBefore('?').trimEnd('/')
                val title = link.attr("title").ifBlank { link.selectFirst("h2, h3, .title")?.text().orEmpty() }.ifBlank { link.text() }.trim()
                if (href.isBlank() || title.isBlank()) return@mapNotNull null
                val cover = (link.selectFirst("img") ?: link.parent()?.selectFirst("img"))?.let { it.imageUrl() }
                SAnime.create().apply {
                    setUrlWithoutDomain(href)
                    this.title = title
                    thumbnail_url = cover
                }
            }
        AnimesPage(animeList, document.select("a[rel=next], a[href*='page=${pageNumber(url) + 1}'], .pagination .next").isNotEmpty())
    }

    override suspend fun fetchAnimeUpdate(anime: SAnime, episodes: List<SEpisode>, fetchDetails: Boolean, fetchEpisodes: Boolean): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val url = absolute(anime.url) + "?lang=es-ES"
        val document = client.newCall(GET(url, headers)).awaitSuccess().use(Response::asJsoup)
        val resultAnime = if (fetchDetails) {
            anime.apply {
                title = document.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { title }
                description = document.selectFirst(".description, .synopsis, meta[name=description]")?.let { it.attr("content").ifBlank { it.text() } }?.trim()
                thumbnail_url = document.selectFirst(".poster img, img[alt*=Portada], main img")?.let { it.imageUrl() } ?: thumbnail_url
                genre = document.select("a[href*='/tag/']").joinToString { it.text().removePrefix("#") }.ifBlank { genre }
                status = if (document.text().contains("Continuará", true)) SAnime.ONGOING else SAnime.COMPLETED
            }
        } else {
            anime
        }

        val resultEpisodes = if (fetchEpisodes) {
            val links = document.select("a[href*='/detail/watch/']").filter { link ->
                val path = link.absUrl("href").substringBefore('?').trimEnd('/')
                path.removePrefix(absolute(anime.url).trimEnd('/')).trim('/').toIntOrNull() != null
            }.distinctBy { it.absUrl("href").substringBefore('?').trimEnd('/') }
            val count = Regex("(?i)(\\d+)\\s*episodios").find(document.text())?.groupValues?.get(1)?.toIntOrNull() ?: links.size
            val base = absolute(anime.url).substringBefore('?').trimEnd('/')
            if (count > links.size && links.size <= 1) {
                (1..count).map { number ->
                    SEpisode.create().apply {
                        setUrlWithoutDomain("$base/$number?lang=es-ES")
                        name = "Episodio $number"
                        episode_number = number.toFloat()
                    }
                }
            } else {
                links.mapIndexedNotNull { index, link ->
                    val href = link.absUrl("href")
                    val number = href.substringBefore('?').substringAfterLast('/').toFloatOrNull() ?: (index + 1f)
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
        val document = client.newCall(GET(absolute(episode.url) + if (episode.url.contains('?')) "" else "?lang=es-ES", headers)).awaitSuccess().use(Response::asJsoup)
        val urls = linkedSetOf<String>()
        document.select("iframe[src], iframe[data-src], video[src], video source[src], a[href], [data-src], [data-embed]").forEach { element ->
            listOf("src", "data-src", "data-embed", "href").forEach { attr -> element.attr(attr).takeIf { it.startsWith("http", true) }?.let(urls::add) }
        }
        Regex("https?:\\\\?/\\\\?/[^\\\"'\\s<>]+", RegexOption.IGNORE_CASE).findAll(document.html()).forEach { urls += it.value.replace("\\/", "/").replace("\\u0026", "&") }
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
                url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true) -> listOf(Video(videoUrl = url, videoTitle = "Narto Drama · vertical", headers = headers))
                else -> emptyList()
            }
            ).distinctBy { it.videoUrl }
    }
    private fun isSupportedHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host.orEmpty().lowercase()
        return listOf("voe", "mp4upload", "mega", "transfer.it", "streamwish", "dood", "vidhide", "streamhide", "yourupload").any(host::contains) ||
            url.substringBefore('?').endsWith(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true)
    }

    private fun absolute(path: String) = if (path.startsWith("http")) path else "$baseUrl/${path.trimStart('/')}"
    private fun org.jsoup.nodes.Element.imageUrl(): String = listOf("src", "data-src", "data-lazy-src", "data-original")
        .firstNotNullOfOrNull { key -> absUrl(key).takeIf { it.isNotBlank() } }
        ?: attr("srcset").ifBlank { attr("data-srcset") }.substringBefore(',').substringBefore(' ')
    private fun pageNumber(url: String) = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    private fun String.encode() = java.net.URLEncoder.encode(this, "UTF-8")
    private fun String.toSlug() = lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
}
