package eu.kanade.tachiyomi.animeextension.en.chikianimation

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Chikianimation :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = "$baseUrl/anime/".toHttpUrl().newBuilder()
            .addQueryParameter("order", "popular")
            .addQueryParameter("page", page.toString())
            .build()
        return client.get(url, headers).use { it.asJsoup().toAnimesPage() }
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = "$baseUrl/anime/".toHttpUrl().newBuilder()
            .addQueryParameter("order", "update")
            .addQueryParameter("page", page.toString())
            .build()
        return client.get(url, headers).use { it.asJsoup().toAnimesPage() }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val path = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        val url = path.toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .build()
        return client.get(url, headers).use { it.asJsoup().toAnimesPage() }
    }

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select(ANIME_SELECTOR).mapNotNull(::animeFromElement).distinctBy { it.url }
        return AnimesPage(animes, selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    private fun animeFromElement(element: Element): SAnime? {
        val link = element.selectFirst("div.bsx > a") ?: return null
        val href = link.absUrl("href")
        if ("/anime/" !in href) return null
        val animeTitle = element.selectFirst("div.tt h2")?.text()?.takeIf { it.isNotEmpty() }
            ?: link.attr("title").takeIf { it.isNotEmpty() }
            ?: return null
        return SAnime.create().apply {
            title = animeTitle
            setUrlWithoutDomain(href)
            thumbnail_url = element.selectFirst("img")?.imageUrl()
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}", headers).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1.entry-title")?.text()?.takeIf { it.isNotEmpty() } ?: anime.title
        thumbnail_url = document.selectFirst("div.thumb img")?.imageUrl()
            ?: document.selectFirst("meta[property=og:image]")?.attr("abs:content")?.takeIf { it.isNotEmpty() }
            ?: anime.thumbnail_url
        description = document.selectFirst("div.entry-content[itemprop=description]")?.text()
            ?.takeIf { it.isNotEmpty() }
        genre = document.select("div.genxed a").joinToString { it.text() }.takeIf { it.isNotEmpty() }
        val statusText = document.select("div.infox div.spe span")
            .firstOrNull { it.text().contains("Status", ignoreCase = true) }
            ?.text()?.lowercase().orEmpty()
        status = when {
            "ongoing" in statusText -> SAnime.ONGOING
            "completed" in statusText -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // A post may cover several episodes ("Episode 73 to 89"), so each one gets its own entry that points at the same page
    private fun parseEpisodes(document: Document): List<SEpisode> = document.select(EPISODE_SELECTOR).flatMap { item ->
        val link = item.selectFirst("a") ?: return@flatMap emptyList()
        val path = link.absUrl("href").toHttpUrlOrNull()?.encodedPath ?: return@flatMap emptyList()
        val rawNumber = item.selectFirst(".epl-num, .num-epi")?.text().orEmpty()
        val date = synchronized(dateFormat) { dateFormat.tryParse(item.selectFirst(".epl-date")?.text()) }
        val audio = item.selectFirst(".epl-sub .status")?.text()?.takeIf { it.isNotEmpty() } ?: "Sub"
        parseEpisodeNumbers(rawNumber).map { number ->
            val canonical = number.toString().removeSuffix(".0")
            SEpisode.create().apply {
                url = "$path#ep=$canonical"
                name = "Episode $canonical"
                episode_number = number
                date_upload = date
                scanlator = audio
            }
        }
    }.distinctBy { it.url }.sortedByDescending { it.episode_number }

    private fun parseEpisodeNumbers(value: String): List<Float> {
        RANGE_REGEX.find(value)?.let { match ->
            val start = match.groupValues[1].toFloat()
            val end = match.groupValues[2].toFloat()
            if (start <= end && end - start <= MAX_EPISODE_RANGE) {
                val numbers = generateSequence(start) { (it + 1f).takeIf { next -> next <= end } }
                    .take(MAX_EPISODE_RANGE + 1)
                    .toList()
                // A fractional start or end ("1 to 2.5") is not reached by whole steps, but it is still an episode
                return if (numbers.last() < end) numbers + end else numbers
            }
        }
        return NUMBER_REGEX.find(value)?.groupValues?.get(1)?.toFloatOrNull()?.let(::listOf).orEmpty()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val pageUrl = "$baseUrl${episode.url.substringBefore('#')}"
        val document = client.get(pageUrl, headers).use { it.asJsoup() }

        // The server picker holds every player as iframe markup (base64 encoded), the page itself only the first one
        val frames = document.select("select.mirror option[value]").mapNotNull { option ->
            val value = option.attr("value")
            val markup = if (value.trimStart().startsWith("<")) {
                value
            } else {
                runCatching { String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
            } ?: return@mapNotNull null
            Jsoup.parseBodyFragment(markup, pageUrl).selectFirst("iframe")
        }.ifEmpty { document.select("#embed_holder iframe") }

        // A request that fails only loses its own server; the error is rethrown when no server could be listed at all
        var failure: IOException? = null
        val counts = mutableMapOf<String, Int>()
        val hosters = frames.mapNotNull { frame ->
            try {
                resolveEmbedUrl(frame, pageUrl)
            } catch (e: IOException) {
                failure = failure ?: e
                null
            }
        }
            .distinct()
            .mapNotNull { url ->
                val server = serverOf(url) ?: return@mapNotNull null
                val count = (counts[server] ?: 0) + 1
                counts[server] = count
                Hoster(hosterUrl = url, hosterName = if (count == 1) server else "$server $count")
            }
        if (hosters.isEmpty()) failure?.let { throw it }
        return hosters
    }

    // The player url is not in the markup: the site's script exchanges the iframe's data-csg token for it
    private suspend fun resolveEmbedUrl(frame: Element, pageUrl: String): String? {
        val token = frame.attr("data-csg")
        if (token.isEmpty()) {
            return frame.absUrl("src").ifEmpty { frame.absUrl("data-src") }.takeIf { it.isNotEmpty() }
        }
        val resolverHeaders = headers.newBuilder()
            .set("Referer", pageUrl)
            .set("X-CSG", "1")
            .build()
        val body = FormBody.Builder()
            .add("action", "csg_r")
            .add("t", token)
            .build()
        // A rejected token only loses its own server, the other players are still listed
        return client.post("$baseUrl/wp-admin/admin-ajax.php", resolverHeaders, body, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) return@use null
            try {
                response.parseAs<EmbedResponse>().u?.takeIf { it.isNotEmpty() }
            } catch (_: SerializationException) {
                null
            }
        }
    }

    private fun serverOf(url: String): String? {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return null
        // Only the registrable name counts (any TLD or subdomain), so "galaxydonghua.evil.com" is not trusted
        val name = host.substringBeforeLast('.').substringAfterLast('.')
        return when {
            name == "dailymotion" || host == "dai.ly" -> SERVER_DAILYMOTION
            name == "galaxydonghua" -> SERVER_GALAXYDONGHUA
            name == "streamtape" -> SERVER_STREAMTAPE
            else -> null
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { serverOf(it.hosterUrl) == server }
    }

    // The extractors make blocking requests, and the WebView one waits on the main thread
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        when (serverOf(hoster.hosterUrl)) {
            SERVER_STREAMTAPE -> streamTapeExtractor.videosFromUrl(hoster.hosterUrl, quality = hoster.hosterName)
            SERVER_DAILYMOTION -> dailymotionExtractor.videosFromUrl(hoster.hosterUrl, prefix = "${hoster.hosterName} - ", baseUrl = baseUrl)
            SERVER_GALAXYDONGHUA -> universalExtractor.videosFromUrl(hoster.hosterUrl, headers, prefix = "${hoster.hosterName} - ")
            else -> emptyList()
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            entries = listOf("Auto", SERVER_STREAMTAPE, SERVER_DAILYMOTION, SERVER_GALAXYDONGHUA),
            entryValues = listOf(PREF_SERVER_DEFAULT, SERVER_STREAMTAPE, SERVER_DAILYMOTION, SERVER_GALAXYDONGHUA),
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
    }

    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }.takeIf { it.isNotEmpty() }

    private val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    companion object {
        private const val ANIME_SELECTOR = "div.listupd article.bs"

        // The anime list pages with a "Next" link, the search results with a numbered pager
        private const val NEXT_PAGE_SELECTOR = "div.hpage a.r, a.next.page-numbers"
        private const val EPISODE_SELECTOR = "div.eplister ul li, div.episodelist ul li"

        private const val MAX_EPISODE_RANGE = 500

        private val RANGE_REGEX = Regex("""(?<!\d)(\d+(?:\.\d+)?)\s*(?:to|through|[-–—])\s*(\d+(?:\.\d+)?)(?!\d)""", RegexOption.IGNORE_CASE)
        private val NUMBER_REGEX = Regex("""(?<![\d.])(\d+(?:\.\d+)?)(?![\d.])""")

        private const val SERVER_STREAMTAPE = "StreamTape"
        private const val SERVER_DAILYMOTION = "Dailymotion"
        private const val SERVER_GALAXYDONGHUA = "GalaxyDonghua"

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "auto"
    }
}
