package eu.kanade.tachiyomi.animeextension.en.animeheaven

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import okhttp3.CacheControl
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class AnimeHeaven : AniSource() {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    // The gate request carries its own "key" cookie, which OkHttp would replace with the jar's cookies.
    // Redirects aren't followed, so that cookie never reaches another host.
    private val noCookieClient by lazy {
        client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return parseChartPage(client.get("$baseUrl/popular.php", headers).asJsoup())
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return parseChartPage(client.get("$baseUrl/new.php", headers).asJsoup())
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isNotEmpty()) {
            if (page > 1) return AnimesPage(emptyList(), false)
            val url = "$baseUrl/search.php".toHttpUrl().newBuilder()
                .addQueryParameter("s", trimmedQuery)
                .build()
            return parseSearchPage(client.get(url, headers).asJsoup())
        }

        val selectedGenre = filters.firstInstanceOrNull<Filters.GenreFilter>()?.selectedValue.orEmpty()
        if (selectedGenre.isNotEmpty()) {
            if (page > 1) return AnimesPage(emptyList(), false)
            val url = "$baseUrl/tags.php".toHttpUrl().newBuilder()
                .addQueryParameter("tag", selectedGenre)
                .build()
            return parseSearchPage(client.get(url, headers).asJsoup())
        }

        return getPopularAnime(page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters below"),
        Filters.GenreFilter(),
    )

    private fun parseChartPage(document: Document): AnimesPage {
        val animes = document.select("div.chart.bc1").mapNotNull {
            parseAnimeElement(it, imageSelector = "img.coverimg", titleSelector = "div.charttitle a")
        }
        return AnimesPage(animes, false)
    }

    private fun parseSearchPage(document: Document): AnimesPage = AnimesPage(parseSimilarElements(document.select("div.similarimg")), false)

    private fun parseSimilarElements(elements: List<Element>): List<SAnime> = elements.mapNotNull {
        parseAnimeElement(it, imageSelector = "img", titleSelector = "div.similarname a")
    }

    private fun parseAnimeElement(element: Element, imageSelector: String, titleSelector: String): SAnime? {
        val link = element.selectFirst("a[href^=anime.php]") ?: return null
        val image = element.selectFirst(imageSelector)
        val title = sequenceOf(element.selectFirst(titleSelector)?.text(), image?.attr("alt"), link.text())
            .firstOrNull { !it.isNullOrBlank() }
            ?: return null

        return SAnime.create().apply {
            this.title = title
            setUrlWithoutDomain(link.absUrl("href"))
            thumbnail_url = image?.absUrl("src")
        }
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val path = anime.url.animePath()
        val document = fetchAnimePage(path)
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, path) else episodes,
        )
    }

    private suspend fun fetchAnimePage(path: String): Document = client.get("$baseUrl$path", headers).asJsoup()

    private fun String.animePath(): String {
        val path = removePrefix(baseUrl)
        return if (path.startsWith("/")) path else "/$path"
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime {
        val infoDiv = document.selectFirst("div.infodiv")
        val yearInfo = infoDiv?.selectFirst("div.infoyear")?.text().orEmpty()
        val episodeCount = EPISODE_COUNT_REGEX.find(yearInfo)?.groupValues?.get(1).orEmpty()
        val score = SCORE_REGEX.find(yearInfo)?.groupValues?.get(1)?.substringBefore("/10")?.toDoubleOrNull()
        val synopsis = infoDiv?.selectFirst("div.infodes")?.text().orEmpty()

        return SAnime.create().apply {
            url = anime.url
            title = infoDiv?.selectFirst("div.infotitle")?.text() ?: anime.title
            thumbnail_url = document.selectFirst("img.posterimg")?.absUrl("src") ?: anime.thumbnail_url
            genre = infoDiv?.select("div.infotags .boxitem")
                ?.map { it.text() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.joinToString()
            // Airing titles list their episode count with a trailing "+"
            status = when {
                episodeCount.endsWith("+") -> SAnime.ONGOING
                episodeCount.isNotEmpty() -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (score != null && score > 0.0) {
                    val stars = (score / 2).toInt().coerceIn(0, 5)
                    append("${"★".repeat(stars)}${"☆".repeat(5 - stars)} ${"%.2f".format(Locale.ROOT, score)}\n\n")
                }
                append(synopsis)
                if (yearInfo.isNotEmpty()) {
                    append("\n\n$yearInfo")
                }
            }.trim()
        }
    }

    // ============================== Episodes ==============================

    private fun parseEpisodes(document: Document, path: String): List<SEpisode> {
        val animeId = path.substringAfter("anime.php?", "").ifEmpty { path.substringAfterLast("/") }

        // A suffix on the label ("12jp", "12un", "7raw") marks another version of that episode
        fun episode(gateKey: String, label: String): SEpisode? {
            val match = EPISODE_LABEL_REGEX.find(label) ?: return null
            val number = match.groupValues[1].toFloatOrNull() ?: return null
            val version = when (val suffix = match.groupValues[2].lowercase()) {
                "" -> null
                "un" -> "Uncensored"
                "raw" -> "RAW"
                else -> suffix.uppercase()
            }
            return SEpisode.create().apply {
                name = "Episode ${number.toString().removeSuffix(".0")}" + version?.let { " ($it)" }.orEmpty()
                episode_number = number
                url = "/gate.php?key=$gateKey&anime=$animeId"
                scanlator = version ?: "Sub"
            }
        }

        val episodes = document.select("a[href*=gate.php], a:has(div.watch2)").mapNotNull { element ->
            val id = element.id().trim()
            val gateKey = if (GATE_KEY_REGEX.matches(id)) {
                id
            } else {
                GATE_CALL_REGEX.find("${element.attr("onclick")} ${element.attr("onmouseover")}")
                    ?.groupValues?.get(1)
                    ?: return@mapNotNull null
            }

            val label = element.selectFirst("div.watch2")?.text()?.takeIf { it.isNotEmpty() }
                ?: EPISODE_REGEX.find(element.text())?.groupValues?.get(1)
                ?: return@mapNotNull null

            episode(gateKey, label)
        }

        // Versions of one episode share its number, so only the gate key tells them apart.
        // Each version stays in its own block, so the next episode doesn't switch version.
        val versions = episodes.map { it.scanlator }.distinct().sortedBy { it != "Sub" }
        return episodes.distinctBy { it.url }
            .sortedWith(compareBy<SEpisode> { versions.indexOf(it.scanlator) }.thenByDescending { it.episode_number })
    }

    // ============================ Video Links =============================

    // The gate page only answers to its "key" cookie, so the episode's web page is its anime page
    override fun getEpisodeUrl(episode: SEpisode): String = animePageUrl(episode.url.substringAfter("anime=", ""))

    private fun animePageUrl(animeId: String) = if (animeId.isNotEmpty()) "$baseUrl/anime.php?$animeId" else "$baseUrl/anime.php"

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterUrl = episode.url,
            hosterName = name,
        ),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val episodeUrl = hoster.hosterUrl
        val gateKey = if (episodeUrl.contains("key=")) {
            episodeUrl.substringAfter("key=").substringBefore("&")
        } else {
            episodeUrl.substringAfterLast("/")
        }
        val animeId = episodeUrl.substringAfter("anime=", "")
        val animeReferer = animePageUrl(animeId)

        val gateHeaders = headers.newBuilder()
            .set("Cookie", "key=$gateKey")
            .set("Referer", animeReferer)
            .build()
        // The stream tokens expire, so never serve the gate page from the cache
        val document = noCookieClient.get("$baseUrl/gate.php", gateHeaders, CacheControl.FORCE_NETWORK).asJsoup()

        val videoHeaders = headers.newBuilder()
            .add("Origin", baseUrl)
            .build()

        return document.findVideoUrls(gateKey)
            .distinct()
            // Mirrors flagged with &error go last
            .sortedBy { it.contains("&error") }
            .mapIndexed { index, url ->
                val serverHost = url.toHttpUrlOrNull()?.host?.substringBefore(".") ?: "server"
                Video(
                    videoUrl = url,
                    videoTitle = "$name - Server ${index + 1} ($serverHost)",
                    headers = videoHeaders,
                )
            }
    }

    private fun Document.findVideoUrls(gateKey: String): List<String> {
        // Decoy sources, such as the one left in an HTML comment, don't carry the episode's gate key
        fun List<String>.usable() = filter { it.contains("?$gateKey&") }

        return select("video source").map { it.absUrl("src") }.usable()
            .ifEmpty { select("a[href*=/video.mp4?]").map { it.absUrl("href") }.usable() }
            // html() writes "&" as "&amp;"
            .ifEmpty { VIDEO_TOKEN_REGEX.findAll(html().replace("&amp;", "&")).map { it.value }.toList().usable() }
    }

    // ============================ Recommendations =========================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = fetchAnimePage(anime.url.animePath())
        // "Related Shows" and "Similar Shows" each follow their own heading
        return document.select("div.info3").mapNotNull { section ->
            val animes = parseSimilarElements(section.select("div.similarimg"))
            if (animes.isEmpty()) return@mapNotNull null
            val heading = section.previousElementSibling()?.takeIf { it.hasClass("linetitle") }?.text()
            Related(heading?.takeIf { it.isNotEmpty() } ?: "Related", animes)
        }
    }

    companion object {
        private val EPISODE_COUNT_REGEX = Regex("""Episodes:\s*(\d+\+?)""", RegexOption.IGNORE_CASE)
        private val SCORE_REGEX = Regex("""Score:\s*(\d+(?:\.\d+)?(?:/10)?)""", RegexOption.IGNORE_CASE)
        private val GATE_KEY_REGEX = Regex("""[0-9a-fA-F]{32}""")
        private val GATE_CALL_REGEX = Regex("""gate[ah]\s*\(\s*["']([a-f0-9]{32})["']""", RegexOption.IGNORE_CASE)
        private val EPISODE_LABEL_REGEX = Regex("""(\d+(?:\.\d+)?)([a-z]*)""", RegexOption.IGNORE_CASE)
        private val EPISODE_REGEX = Regex("""Episode\s*(\d+(?:\.\d+)?[a-z]*)""", RegexOption.IGNORE_CASE)
        private val VIDEO_TOKEN_REGEX = Regex("""https?://[a-z0-9.]+/video\.mp4\?[a-f0-9]+&[a-f0-9]+(?:&error\d*)?""")
    }
}
