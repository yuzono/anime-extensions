package eu.kanade.tachiyomi.animeextension.es.nekoanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.nodes.Document
import java.text.Normalizer

@Source
abstract class NekoAnime : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(5)

    private fun htmlHeaders(referer: String): Headers = headers.newBuilder()
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
        .set("Referer", referer)
        .build()

    private fun ajaxHeaders(referer: String): Headers = headers.newBuilder()
        .set("X-Requested-With", "XMLHttpRequest")
        .set("Referer", referer)
        .set("Origin", baseUrl)
        .set("Accept", "application/json, text/javascript, */*; q=0.01")
        .set("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
        .build()

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchDocument(genreUrl("accion", page)).toResultsPage(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return fetchDocument("$baseUrl/").toHomePage()
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isNotBlank()) {
            val q = Normalizer.normalize(query.lowercase(), Normalizer.Form.NFD)
                .replace(DIACRITICS_REGEX, "")
                .replace(' ', '_')
                .replace(SLUG_REGEX, "")
                .trim('_')
            val url = buildString {
                append(baseUrl).append("/search/").append(q).append("/")
                if (page > 1) append("$page/")
            }
            return fetchDocument(url).toResultsPage(page)
        }
        val genreSlug = filters.firstInstanceOrNull<GenreFilter>()?.toSlug()
            ?: return getPopularAnime(page)
        return fetchDocument(genreUrl(genreSlug, page)).toResultsPage(page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(GenreFilter())

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime = anime, episodes = episodes)
        }
        val document = fetchDocument("$baseUrl${anime.url}")
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime.url) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.anim-title")?.text()
            ?.takeIf { it.isNotEmpty() } ?: anime.title
        thumbnail_url = document.selectFirst("div.anim-img img[src]")?.absUrl("src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotEmpty() }
            ?: anime.thumbnail_url
        description = document.select("div.synopsis > p")
            .joinToString("\n") { it.text() }
            .takeIf { it.isNotEmpty() } ?: anime.description
        genre = document.select("nav.cont-genres > a.lnk-genre")
            .joinToString { it.text() }
            .takeIf { it.isNotEmpty() } ?: anime.genre
        status = parseStatus(document.selectFirst("p.ani-status > span.air_status")?.text().orEmpty())
            .takeIf { it != SAnime.UNKNOWN } ?: anime.status
        initialized = true
    }

    private fun parseEpisodes(document: Document, animeUrl: String): List<SEpisode> {
        val scriptText = document.select("script")
            .firstOrNull { it.data().contains("var li") }
            ?.data()
            ?: throw Exception("Episode list script not found")
        val arrayStr = EPISODES_REGEX.find(scriptText)?.groupValues?.get(1)
            ?: throw Exception("Unexpected episode list format")
        val slug = animeUrl.trimEnd('/')
        return arrayStr.parseAs<JsonArray>().mapNotNull { row ->
            val arr = row as? JsonArray ?: return@mapNotNull null
            val numStr = arr.getOrNull(1).safeStringOrNull() ?: return@mapNotNull null
            val num = numStr.toFloatOrNull() ?: return@mapNotNull null
            val hash = arr.getOrNull(2).safeStringOrNull() ?: return@mapNotNull null
            SEpisode.create().apply {
                url = "$slug/$numStr/"
                name = "Episodio $numStr"
                episode_number = num
                preview_url = "$CDN_BASE$hash.webp"
            }
        }.sortedByDescending { it.episode_number }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = "$baseUrl${episode.url}"
        val nekocode = fetchDocument(episodeUrl)
            .selectFirst("meta[property=nekocode]")
            ?.attr("content")
            ?.takeIf { it.isNotEmpty() }
            ?: throw Exception("nekocode not found on the episode page")
        val fields = mapOf(
            "FirstGet" to "true",
            "InfoApi" to "true",
            "nekocode" to nekocode,
        )
        val parsed = postMultipart(episodeUrl, fields).parseAs<FirstResponse>()
        return parsed.servers.parseAs<JsonArray>().mapNotNull { row ->
            val arr = row as? JsonArray ?: return@mapNotNull null
            val name = arr.getOrNull(0).safeStringOrNull() ?: return@mapNotNull null
            val quality = arr.getOrNull(1).safeStringOrNull().orEmpty()
            val srvid = arr.getOrNull(2).safeStringOrNull() ?: return@mapNotNull null
            val internal = HosterInternal(
                episodeUrl = episode.url,
                src = name,
                srvid = srvid,
                nekocode = parsed.randomApiKey,
            ).toJsonString()
            Hoster(
                hosterUrl = episodeUrl,
                hosterName = "$name $quality".trim(),
                internalData = internal,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        if (hoster.internalData.isBlank()) return emptyList()
        val internal = hoster.internalData.parseAs<HosterInternal>()
        val episodeUrl = "$baseUrl${internal.episodeUrl}"
        val fields = mapOf(
            "srvid" to internal.srvid,
            "src" to internal.src,
            "nekocode" to internal.nekocode,
        )
        val video = postMultipart(episodeUrl, fields).parseAs<VideoResponse>()
        if (!video.local || video.server.isEmpty()) return emptyList()
        val streamUrl = buildString {
            append(video.server)
            append(video.slash)
            append(video.type)
            append(video.slash)
            append(video.id)
            append(video.slash)
            append(video.numbercod)
            append(video.slash)
            append(video.session)
            append(video.slash)
        }
        // The player doesn't use OkHttp's cookie jar; forward only the cookies
        // scoped to the stream's own host.
        val cookies = client.cookieJar.loadForRequest(streamUrl.toHttpUrl())
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .set("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
            .apply {
                if (cookies.isNotEmpty()) {
                    set("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" })
                }
            }
            .build()
        return listOf(
            Video(
                videoUrl = streamUrl,
                videoTitle = hoster.hosterName,
                headers = streamHeaders,
            ),
        )
    }

    private suspend fun fetchDocument(url: String): Document = client.get(url, htmlHeaders(url)).asJsoup()

    private suspend fun postMultipart(url: String, fields: Map<String, String>): Response {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply { fields.forEach { (k, v) -> addFormDataPart(k, v) } }
            .build()
        return client.post(url, ajaxHeaders(url), body)
    }

    private fun genreUrl(slug: String, page: Int): String = buildString {
        append(baseUrl).append("/genre/").append(slug).append("/")
        if (page > 1) append("$page/")
    }

    private fun Document.toHomePage(): AnimesPage {
        val animes = select("div#dt-animes article.item.animes").map { article ->
            SAnime.create().apply {
                val link = article.selectFirst("div.poster a[href]")
                    ?: article.selectFirst("a[href]")!!
                setUrlWithoutDomain(link.absUrl("href"))
                title = article.selectFirst("h3.serie")?.text()
                    ?: article.selectFirst("div.title")?.text()
                    ?: link.text()
                thumbnail_url = article.selectFirst("div.poster img[src]")?.absUrl("src")
            }
        }
        return AnimesPage(animes, false)
    }

    private fun Document.toResultsPage(page: Int): AnimesPage {
        val animes = select("div.search-page div.result-item article").map { article ->
            SAnime.create().apply {
                val link = article.selectFirst("div.image a[href]")
                    ?: article.selectFirst("a[href]")!!
                setUrlWithoutDomain(link.absUrl("href"))
                title = article.selectFirst("div.title a")?.text()
                    ?: article.selectFirst("div.title")?.text()
                    ?: link.text()
                thumbnail_url = article.selectFirst("div.image img[src]")?.absUrl("src")
                status = when {
                    article.selectFirst("span.st_finished") != null -> SAnime.COMPLETED
                    article.selectFirst("span.st_ongoing") != null -> SAnime.ONGOING
                    else -> SAnime.UNKNOWN
                }
            }
        }
        // The site clamps out-of-range pages to the last one, so only continue
        // when the pagination actually links to the next page number.
        val hasNext = select("div.pagination a[href]").any { link ->
            link.absUrl("href").toHttpUrlOrNull()
                ?.pathSegments?.mapNotNull { it.toIntOrNull() }?.lastOrNull() == page + 1
        }
        return AnimesPage(animes, hasNext)
    }

    private fun parseStatus(value: String): Int {
        val s = value.lowercase()
        return when {
            "emis" in s || "ongoing" in s -> SAnime.ONGOING
            "finalizado" in s || "finished" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // stringOrNull throws on non-primitive cells; skip malformed rows instead.
    private fun JsonElement?.safeStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val CDN_BASE = "https://cdn.nekoanime.mx/assets/images/videos/neko_"
        private val EPISODES_REGEX = Regex("""var\s+li\s*=\s*(\[.*]);""", RegexOption.DOT_MATCHES_ALL)
        private val DIACRITICS_REGEX = Regex("\\p{Mn}+")
        private val SLUG_REGEX = Regex("[^a-z0-9_-]")
    }
}
