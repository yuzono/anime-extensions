package eu.kanade.tachiyomi.animeextension.en.myrunningman

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class MyRunningMan : AniSource() {

    override val supportsLatest = true

    // Cloudflare answers with error 1015 when pages are requested too quickly
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 1, period = 2.seconds) { url ->
        url.host == baseUrl.toHttpUrl().host && !url.encodedPath.startsWith("/assets/")
    }

    private val ajaxHeaders get() = headersBuilder()
        .set("X-Requested-With", "XMLHttpRequest")
        .set("Referer", "$baseUrl/")
        .build()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = episodeListing("mostwatched", page)

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = episodeListing("newest", page)

    private suspend fun episodeListing(sort: String, page: Int): AnimesPage {
        val document = client.get("$baseUrl/episodes/$sort/$page").asJsoup()
        val animes = document.select("table > tbody > tr").mapNotNull(::animeFromRow)
        val hasNextPage = document.selectFirst("li > a[aria-label=Next]") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromRow(element: Element): SAnime? {
        val link = element.selectFirst("p > strong > a") ?: return null
        return SAnime.create().apply {
            title = link.text()
            setUrlWithoutDomain(link.absUrl("href"))
            thumbnail_url = element.selectFirst("img")?.absUrl("src")
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null) {
            val segments = queryUrl.pathSegments
            val id = segments.getOrNull(1)?.takeIf {
                queryUrl.host.removePrefix("www.") == baseUrl.toHttpUrl().host.removePrefix("www.") &&
                    segments.first() == "ep" && it.isNotEmpty()
            } ?: throw Exception("Unsupported url")
            return searchById(id)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            return searchById(query.removePrefix(PREFIX_SEARCH).trim())
        }

        val url = "$baseUrl/_search.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .build()
        // Results also include guests, whose value is a guest slug
        val animes = client.get(url, ajaxHeaders).parseAs<List<SearchResultDto>>().filter { it.rmtype == null || it.rmtype == "episode" }.map {
            SAnime.create().apply {
                this.url = "/ep/${it.value}"
                title = it.label
                thumbnail_url = thumbnailUrl(it.value)
            }
        }
        return AnimesPage(animes, false)
    }

    private suspend fun searchById(id: String): AnimesPage {
        val document = client.get("$baseUrl/ep/$id").asJsoup()
        val anime = animeDetailsParse(document).apply {
            setUrlWithoutDomain(document.location())
            initialized = true
        }
        return AnimesPage(listOf(anime), false)
    }

    // Episodes from 397 on only have temporary thumbnails
    private fun thumbnailUrl(id: String): String = buildString {
        append("$baseUrl/assets/epimg/${id.padStart(3, '0')}")
        if ((id.toIntOrNull() ?: 1) > 396) append("_temp")
        append(".jpg")
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        // Each entry is a single episode, so details and the episode come from the same page
        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) listOf(episodeFromDocument(document)) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("div.container h1")!!.text()

        val row = document.selectFirst("div.row")
        thumbnail_url = row?.selectFirst("p > img")?.absUrl("src")
        artist = row?.select("li > a[href*=guest/]")?.eachText()?.joinToString()?.takeIf(String::isNotEmpty)
        genre = row?.select("li > a[href*=tag/]")?.eachText()?.joinToString()?.takeIf(String::isNotEmpty)

        description = row?.select("p:has(i[class*=fa-])")?.eachText()
            ?.filterNot { it.startsWith("Appearances") || it.startsWith("Tags") }
            ?.joinToString("\n") {
                when {
                    it.startsWith("Watches") || it.startsWith("Faves") -> it.substringBefore(" (")
                    else -> it
                }
            }?.takeIf(String::isNotEmpty)

        val comingSoon = document.selectFirst("div.alert:contains(Coming soon)") != null
        status = if (comingSoon) SAnime.ONGOING else SAnime.COMPLETED
        update_strategy = if (comingSoon) AnimeUpdateStrategy.ALWAYS_UPDATE else AnimeUpdateStrategy.ONLY_FETCH_ONCE
    }

    // ============================== Episodes ==============================
    private fun episodeFromDocument(document: Document) = SEpisode.create().apply {
        setUrlWithoutDomain(document.location())
        name = document.selectFirst("div.container h1")!!.text()
        episode_number = document.selectFirst("div#userepoptions")
            ?.attr("data-ep")
            ?.toFloatOrNull()
            ?: 1F
        date_upload = document.selectFirst("p:contains(Broadcast Date)")
            ?.text()
            ?.substringAfter(": ")
            ?.substringBefore(" ")
            .let(DATE_FORMAT::tryParse)
    }

    // ============================ Video Links =============================
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK).asJsoup()
        val players = document.select("a.changePlayer")
        if (players.isEmpty() && document.selectFirst("div.alert:contains(log in to watch)") != null) {
            throw Exception("Log in to myrunningman.com in WebView to watch episodes")
        }
        return players
            .mapNotNull { element -> playerOf(element.attr("data-url")) }
            .distinctBy { it.url }
            .map { player ->
                Hoster(
                    hosterUrl = player.url,
                    hosterName = player.name,
                    internalData = document.location(),
                )
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (hoster.hosterName) {
            DOOD -> doodExtractor.videosFromUrl(url)
            MIXDROP -> mixdropExtractor.videosFromUrl(url, referer = hoster.internalData.ifEmpty { "$baseUrl/" })
            STREAMTAPE -> streamtapeExtractor.videosFromUrl(url)
            else -> emptyList()
        }
    }

    // data-url is the player type letter followed by the video id, all ROT13-encoded
    private fun playerOf(encoded: String): Player? {
        val decoded = encoded.map(::rot13).joinToString("")
        val videoId = decoded.drop(1).takeIf(String::isNotEmpty) ?: return null
        return when (decoded.first()) {
            'd' -> Player(DOOD, "https://$DOOD_HOST/e/$videoId")
            'm' -> Player(MIXDROP, "https://$MIXDROP_HOST/e/$videoId")
            't' -> Player(STREAMTAPE, "https://$STREAMTAPE_HOST/e/$videoId")
            else -> null
        }
    }

    private fun rot13(char: Char): Char = when (char) {
        in 'a'..'z' -> 'a' + (char - 'a' + 13) % 26
        in 'A'..'Z' -> 'A' + (char - 'A' + 13) % 26
        else -> char
    }

    private class Player(val name: String, val url: String)

    @Serializable
    class SearchResultDto(val value: String, val label: String, val rmtype: String? = null)

    companion object {
        const val PREFIX_SEARCH = "id:"

        private const val DOOD = "Doodstream"
        private const val MIXDROP = "MixDrop"
        private const val STREAMTAPE = "Streamtape"

        private const val DOOD_HOST = "dooood.com"
        private const val MIXDROP_HOST = "mixdrop.ag"
        private const val STREAMTAPE_HOST = "streamtape.com"

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
    }
}
