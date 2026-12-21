package eu.kanade.tachiyomi.animeextension.hi.animedekho

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.delay
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * The watch API is gated for 24 hours behind an ad shortener. The gate page holds the site's own
 * verify link, which the site accepts once its shortener form is posted and a few seconds have
 * passed since the link was issued; visiting it sets the `dgt_verified` cookie.
 */
@Source
abstract class AnimeDekho : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = browse(page, null, "")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val segments = url.pathSegments
            if (url.host != baseUrl.toHttpUrl().host || segments.size < 2 || segments[0] !in listOf("series", "movie")) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${segments[0]}/${segments[1]}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        val type = TYPES[filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0].second
        return browse(page, query.trim().ifEmpty { null }, type)
    }

    private suspend fun browse(page: Int, query: String?, type: String): AnimesPage {
        val url = "$baseUrl/browse/".toHttpUrl().newBuilder().apply {
            query?.let { addQueryParameter("q", it) }
            if (type.isNotEmpty()) addQueryParameter("type", type)
            if (page > 1) addQueryParameter("pg", page.toString())
        }.build()
        val document = client.get(url).useAsJsoup()
        val animes = document.select("a.dgt-card[href]").mapNotNull { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = card.selectFirst(".dgt-card__title")?.text()?.ifEmpty { null } ?: return@mapNotNull null
                thumbnail_url = card.selectFirst("img")?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, document.selectFirst("a.next.page-numbers") != null)
    }

    override fun getFilterList() = AnimeFilterList(TypeFilter())

    private class TypeFilter : AnimeFilter.Select<String>("Type", TYPES.map { it.first }.toTypedArray())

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
        val snapshot = document.selectFirst("#dgt-title[data-snapshot]")!!.attr("data-snapshot").parseAs<SnapshotDto>()
        title = snapshot.title
        thumbnail_url = snapshot.poster
        genre = snapshot.genres.joinToString().ifEmpty { null }
        description = buildString {
            document.selectFirst("#dgt-overview")?.text()?.let { append(it) }
            val meta = listOfNotNull(
                snapshot.year?.let { "Year: $it" },
                snapshot.rating?.let { "Rating: $it" },
                snapshot.audio?.let { "Audio: $it" },
            )
            if (meta.isNotEmpty()) append("\n\n").append(meta.joinToString("\n"))
        }.trim().ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    // An episode url is its page, with the ids the watch api takes as the fragment: `#post:episode`
    private suspend fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val title = document.selectFirst("#dgt-title")!!
        val seriesId = title.attr("data-series").toIntOrNull() ?: 0
        if (seriesId == 0) {
            val postId = document.selectFirst("[data-post]")?.attr("data-post") ?: return emptyList()
            return listOf(
                SEpisode.create().apply {
                    url = "${anime.url}#$postId:0"
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        val seasons = document.selectFirst("#dgt-season-tabs[data-tabs]")?.attr("data-tabs")
            ?.parseAs<List<SeasonTabDto>>()?.map { it.season }
            ?.ifEmpty { null } ?: listOf(1)
        return seasons.parallelFlatMap { season ->
            client.get("$baseUrl/wp-json/dgt/v1/episodes?series=$seriesId&season=$season").parseAs<EpisodesResponse>().episodes
        }.sortedWith(compareByDescending<EpisodeDto> { it.season }.thenByDescending { it.episode })
            .map { it.toSEpisode(seriesId) }
    }

    private fun EpisodeDto.toSEpisode(seriesId: Int) = SEpisode.create().apply {
        setUrlWithoutDomain(this@toSEpisode.url)
        url = "$url#$seriesId:$id"
        val number = episode.toString().removeSuffix(".0")
        val label = label ?: "S$season E$number"
        val title = this@toSEpisode.name
        name = if (title.isNullOrBlank() || title == "Episode $number") label else "$label - $title"
        episode_number = episode
    }

    override fun getEpisodeUrl(episode: SEpisode) = baseUrl + episode.url.substringBefore('#')

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (postId, episodeId) = episode.url.substringAfter('#').split(':').map { it.toInt() }
        val page = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).bodyString()
        val nonce = NONCE_REGEX.find(page)?.groupValues?.get(1)

        var watch = watch(postId, episodeId, nonce)
        if (watch.gated) {
            watch.gate?.let { passGate(it) }
            watch = watch(postId, episodeId, nonce)
            if (watch.gated) throw Exception("Could not pass the site's access gate; open the episode in WebView once")
        }

        return watch.sources.filter { it.kind == "embed" }
            .parallelMapNotNull { source ->
                val url = runCatching { playableUrl(source.embed) }.getOrNull() ?: return@parallelMapNotNull null
                val name = listOfNotNull(source.server, source.quality?.ifBlank { null }).joinToString(" - ")
                Hoster(hosterUrl = url, hosterName = name, internalData = url)
            }.distinctBy { it.internalData }
    }

    private suspend fun watch(postId: Int, episodeId: Int, nonce: String?): WatchResponse {
        val watchHeaders = headers.newBuilder()
            .set("Origin", baseUrl)
            .apply { nonce?.let { set("x-wp-nonce", it) } }
            .build()
        return client.post("$baseUrl/wp-json/dgt/v1/watch", watchHeaders, WatchRequest(postId, episodeId).toJsonRequestBody())
            .parseAs<WatchResponse>()
    }

    /** Follows the gate page's own verify link, retried at the times the site waits for. */
    private suspend fun passGate(gateUrl: String) {
        val gate = client.get(gateUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val verifyUrl = gate.selectFirst("input[name=shortlink]")?.attr("value")?.ifEmpty { null }
            ?: VERIFY_REGEX.find(gate.outerHtml())?.value?.replace("&#038;", "&")
            ?: throw Exception("No verify link on the access gate")
        val postLink = gate.selectFirst("input[name=postlink]")?.attr("value").orEmpty()

        val formHeaders = headers.newBuilder().set("Referer", gateUrl).build()
        val form = FormBody.Builder().add("postlink", postLink).add("shortlink", verifyUrl).build()
        noRedirectClient.post("$baseUrl/skip/vshort.php", formHeaders, form, ensureSuccess = false).close()

        val link = verifyUrl.toHttpUrl()
        val issuedAt = link.queryParameter("i")?.toLongOrNull()
        val expiresAt = link.queryParameter("e")?.toLongOrNull()
        for (target in if (issuedAt != null) listOf(4L, 12L, 30L, 75L) else listOf(10L, 45L)) {
            val now = System.currentTimeMillis() / 1000
            if (expiresAt != null && now > expiresAt - 5) break
            val wait = (issuedAt ?: now) + target - now
            if (wait > 0) delay(wait * 1000)
            val verified = noRedirectClient.get(link, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                .use { response -> response.headers("Set-Cookie").any { it.startsWith("dgt_verified=") } }
            if (verified) return
        }
    }

    /** The player of a server this source can play, unwrapping the site's own player pages. */
    private suspend fun playableUrl(embed: String): String? {
        val url = embed.toHttpUrlOrNull() ?: return null
        if (url.host != baseUrl.toHttpUrl().host) return url.toString().takeIf(::isSupported)
        if (url.encodedPath.endsWith("/play2.php")) {
            return url.queryParameter("id")?.let { String(Base64.decode(it, Base64.DEFAULT)) }?.takeIf(::isSupported)
        }
        val page = client.get(url, CacheControl.FORCE_NETWORK).bodyString()
        val src = Jsoup.parse(page, url.toString()).selectFirst("iframe[src]")?.absUrl("src") ?: return null
        return src.takeIf(::isSupported)
            ?: src.toHttpUrlOrNull()?.takeIf { it.encodedPath.endsWith("/play2.php") }?.let { playableUrl(it.toString()) }
    }

    private fun isSupported(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return FireplayerExtractor.isFireplayerUrl(url) || AbyssExtractor.isAbyssHost(host) || "vidmoly" in host
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.internalData
        val prefix = "${hoster.hosterName} - "
        return when {
            FireplayerExtractor.isFireplayerUrl(url) -> fireplayerExtractor.videosFromUrl(url, "$baseUrl/", prefix)
            AbyssExtractor.isAbyssHost(url.toHttpUrl().host) -> abyssExtractor.videosFromUrl(url, prefix)
            else -> vidMolyExtractor.videosFromUrl(url, prefix)
        }
    }

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }

    companion object {
        private val NONCE_REGEX = Regex("""nonce["']?\s*[:=]\s*["']([0-9a-f]+)["']""")
        private val VERIFY_REGEX = Regex("""https?://[^"'\s<>]*\?dgt_verify=1[^"'\s<>]*""")
        private val TYPES = listOf(
            "All" to "",
            "Series" to "series",
            "Movies" to "movies",
        )
    }
}
