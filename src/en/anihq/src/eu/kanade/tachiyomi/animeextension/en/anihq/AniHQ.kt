package eu.kanade.tachiyomi.animeextension.en.anihq

import androidx.preference.PreferenceScreen
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

@Source
abstract class AniHQ :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(5) { it.host == baseHost }

    // Episode lists the previous version cached in the preferences
    private val preferences by getPreferencesLazy {
        val keys = all.keys.filter { it.startsWith("episode_cache_") }
        if (keys.isNotEmpty()) edit().apply { keys.forEach(::remove) }.apply()
    }

    private val filters by lazy { Filters(baseUrl, client, preferences) }

    private val preferredQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

    private val preferredServer: String
        get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT

    private val preferredAudio: String
        get() = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT

    private val hiddenServers: Set<String>
        get() = preferences.getStringSet(PREF_HIDE_HOSTERS_KEY, emptySet()).orEmpty()

    private val preferredTitleLanguage: String
        get() = preferences.getString(PREF_TITLE_KEY, PREF_TITLE_DEFAULT) ?: PREF_TITLE_DEFAULT

    private val baseHost: String
        get() = baseUrl.toHttpUrl().host

    private val ajaxUrl: String
        get() = "$baseUrl/wp-admin/admin-ajax.php"

    // =============================== Nonce ================================
    @Volatile
    private var searchNonce: String? = null

    private suspend fun getSearchNonce(): String = searchNonce
        ?: client.get("$baseUrl/").useAsJsoup()
            .selectFirst("script#kira-js-holder-js-before")
            ?.let { script ->
                // Served inline or as a base64 data: src
                script.attr("src").substringAfter("base64,", "").ifEmpty { null }?.decodeBase64()?.utf8() ?: script.data()
            }
            ?.let { nonceRegex.find(it)?.groupValues?.get(1) }
            ?.also { searchNonce = it }
        ?: throw Exception("Could not fetch search nonce")

    // =============================== Browse ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = search(page) {
        add("s_keyword", "")
        add("orderby", "popular")
        add("order", "DESC")
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = search(page) {
        add("s_keyword", "")
        add("orderby", "updated")
        add("order", "DESC")
    }

    private suspend fun search(page: Int, params: FormBody.Builder.() -> Unit): AnimesPage {
        suspend fun call() = client.post(ajaxUrl, searchBody(page, params)).parseAs<SearchResponseDto>()

        val results = try {
            call()
        } catch (e: HttpException) {
            if (e.code != 403) throw e
            searchNonce = null
            call()
        }

        val animes = Jsoup.parseBodyFragment(results.data.html, baseUrl).parseAnimes()
        return AnimesPage(animes, results.data.currentPage < results.data.maxPages)
    }

    private suspend fun searchBody(page: Int, params: FormBody.Builder.() -> Unit) = FormBody.Builder()
        .add("action", "advanced_search")
        .add("nonce", getSearchNonce())
        .add("page", page.toString())
        .apply(params)
        .build()

    // =============================== Search ===============================
    override fun getFilterList(): AnimeFilterList = filters.getFilterList()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val queryUrl = query.toHttpUrlOrNull()
        if (queryUrl != null) {
            if (queryUrl.host != baseHost) {
                throw Exception("Unsupported url")
            }
            val id = when (queryUrl.pathSegments.getOrNull(0)) {
                "anime-show" -> queryUrl.pathSegments.getOrNull(1)
                "watch" -> queryUrl.pathSegments.getOrNull(1)?.let { toAnimeShowSlug(it) }
                else -> null
            } ?: throw Exception("Unsupported url")
            val details = getAnimeDetails(SAnime.create().apply { url = "$id/" })
            return AnimesPage(listOf(details), false)
        }

        return search(page) {
            add("s_keyword", query)
            filters.filterIsInstance<Filters.QueryParameterFilter>().forEach {
                val (name, values) = it.toQueryParameter()
                values.forEach { value -> add(name, value) }
            }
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

        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(anime, document) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(document) else episodes,
        )
    }

    private suspend fun parseDetails(anime: SAnime, document: Document): SAnime {
        val isCanonical = document.location().contains("/anime-show/${anime.url}")

        val href = if (!isCanonical) {
            document.selectFirst("link[rel='canonical']")
                ?.attr("abs:href")
                ?.toHttpUrlOrNull()
                ?.takeIf { it.host == baseHost && it.toString().trimEnd('/') != document.location().trimEnd('/') }
        } else {
            null
        }

        val realDoc: Document = if (href != null) client.get(href).useAsJsoup() else document

        val info: Map<String, String> = realDoc
            .selectFirst("dl.space-y-3")
            ?.select("dt")
            ?.associate { it.text() to it.nextElementSibling()?.text().orEmpty() }
            ?: emptyMap()

        fun infoValue(label: String): String? = info[label]?.takeIf { it.isNotBlank() && !it.equals("N/A", ignoreCase = true) }

        val mainTitle = (
            realDoc.selectFirst("title")?.text()
                ?: realDoc.select("h1 span").lastOrNull()?.text()
            )
            ?.cleanTitle()
            ?.takeIf(String::isNotBlank)
            ?: throw Exception("Could not find title")

        val aired = infoValue("Aired")

        val score = realDoc.selectFirst("svg.lucide-star + span")?.text()?.toFloatOrNull()

        val overview = cleanSynopsis(
            realDoc.selectFirst("section[aria-label='Anime Overview'] p")?.html(),
        )

        val h1Spans = realDoc.select("h1 span").map { it.text() }
        val browseTitle = h1Spans.firstOrNull().orEmpty()

        return SAnime.create().apply {
            url = realDoc.location().substringAfterLast("/anime-show/")
            title = when (preferredTitleLanguage) {
                "native" -> infoValue("Native") ?: mainTitle
                "japanese" -> browseTitle.takeIf(String::isNotBlank) ?: mainTitle
                "english" -> infoValue("English") ?: mainTitle
                else -> mainTitle
            }
            thumbnail_url = realDoc.selectFirst("img.wp-post-image")?.attr("abs:src")
                ?: realDoc.selectFirst("meta[property='og:image']")?.attr("content")
            genre = (
                infoValue("Genres")?.let { listOfNotNull(it, infoValue("Tags")).joinToString() }
                    ?: realDoc.select("div.flex a.hover\\:text-white")
                        .joinToString { it.text() }.takeIf(String::isNotBlank)
                )
                ?.replace(INFO_SEPARATOR_REGEX, ", ")
            author = infoValue("Studios")
            status = when {
                aired == null -> anime.status
                aired.startsWith("?") -> SAnime.UNKNOWN
                aired.endsWith("?") -> SAnime.ONGOING
                else -> SAnime.COMPLETED
            }
            description = listOfNotNull(
                score?.takeIf { it > 0f }?.let { s ->
                    val stars = (s / 2).roundToInt().coerceIn(0, 5)
                    "${"★".repeat(stars)}${"☆".repeat(5 - stars)} $s"
                },
                overview,
                listOfNotNull(
                    infoValue("Type")?.let { "**Type:** $it" },
                    infoValue("Episodes")?.let { "**Episodes:** $it" },
                    aired?.let { "**Aired:** $it" },
                    listOfNotNull(infoValue("Season"), infoValue("Released Year")).joinToString(" ").ifEmpty { null }?.let { "**Season:** $it" },
                    infoValue("Producers")?.let { "**Producers:** $it" },
                    infoValue("Licensors")?.let { "**Licensors:** $it" },
                    (h1Spans + listOfNotNull(infoValue("English"), infoValue("Native")) + infoValue("Synonyms")?.split(INFO_SEPARATOR_REGEX).orEmpty())
                        .filter { it.isNotBlank() && it != title }
                        .distinct()
                        .ifEmpty { null }
                        ?.let { "**Alternative Titles:** ${it.joinToString()}" },
                )
                    .joinToString("\n")
                    .ifEmpty { null },
            ).joinToString("\n\n").takeIf(String::isNotBlank)
        }
    }

    private fun String.cleanTitle(): String = replace(titleCleanRegex, "").trim().trimEnd('-', '–', '—', '|', ' ')

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/anime-show/${anime.url}"

    // ============================== Related ===============================
    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animeId = client.get(getAnimeUrl(anime)).useAsJsoup().findAnimeId() ?: return emptyList()
        val dto = client.get("$baseUrl/wp-json/kiranime/v1/widget?name=recommended&id=$animeId")
            .parseAs<RecommendedResponseDto>()
        return listOf(Related("Recommended", Jsoup.parseBodyFragment(dto.html, baseUrl).parseAnimes()))
    }

    private fun toAnimeShowSlug(slug: String): String? = watchEpisodeRegex.find(slug)?.let { it.groupValues[1] + it.groupValues[2] }

    private fun Document.parseAnimes(): List<SAnime> = select("article.anime-card").mapNotNull { card ->
        val element = card.selectFirst("h3 > a.stretched-link") ?: return@mapNotNull null
        val episodeUrl = element.attr("abs:href").ifBlank { return@mapNotNull null }

        val slug = card.selectFirst("button[onclick*='anime-show']")?.attr("onclick")
            ?.let { animeShowUrlRegex.find(it)?.value?.substringAfterLast("/anime-show/") }
            ?: toAnimeShowSlug(episodeUrl.substringAfterLast("/watch/").trimEnd('/'))
            ?: return@mapNotNull null

        SAnime.create().apply {
            thumbnail_url = card.selectFirst("img")?.attr("abs:src")
            title = (element.attr("title").ifBlank { element.selectFirst("span")?.text() ?: element.text() })
                .cleanTitle()
                .ifBlank { return@mapNotNull null }
            status = (
                card.selectFirst("div.absolute.top-2.right-2 span")
                    ?: card.selectFirst("[class*='-status']")
                )
                ?.text()?.let(::parseStatus) ?: SAnime.UNKNOWN
            url = slug
        }
    }

    // ============================== Episodes ==============================
    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/watch/${episode.url}/"

    private suspend fun fetchEpisodes(document: Document): List<SEpisode> {
        // Newest first; a title with a single episode has no list on its watch page
        val watchLinks = document.select("a[href*='/watch/'][title]")
        val latest = watchLinks.firstOrNull() ?: return emptyList()
        val animeId = document.findAnimeId()

        val (items, dates) = coroutineScope {
            val itemsAsync = async { client.get(latest.absUrl("href")).useAsJsoup().select("a.episode-list-item") }
            // Release dates of the newest 20
            val datesAsync = animeId?.let { id -> async { fetchReleases(id) } }
            itemsAsync.await() to datesAsync?.await().orEmpty()
                .associate { it.url.substringAfter("/watch/").trimEnd('/') to DATE_FORMAT.tryParse(it.released) }
        }

        val episodes = if (items.isEmpty()) {
            if (watchLinks.size > 1) throw Exception("Episode list not found")
            val number = EPISODE_NUMBER_REGEX.find(latest.attr("title"))?.groupValues?.get(1)
            listOf(episode(latest.absUrl("href"), number, null))
        } else {
            items.reversed().map { item ->
                episode(
                    item.absUrl("href"),
                    item.attr("data-episode-search-query"),
                    item.selectFirst(".episode-list-item-title")?.text(),
                )
            }
        }
        return episodes.onEach { it.date_upload = dates[it.url] ?: 0L }
    }

    private suspend fun fetchReleases(animeId: String): List<EpisodeItemDto> = try {
        client.get("$ajaxUrl?action=get_episodes&anime_id=$animeId&page=1&order=desc")
            .parseAs<EpisodeResponseDto>().data.episodes
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun episode(href: String, number: String?, title: String?) = SEpisode.create().apply {
        url = href.substringAfter("/watch/").trimEnd('/')
        name = listOfNotNull(
            number?.let { "Episode $it" },
            title?.takeIf { number == null || it != "Episode $number" },
        ).joinToString(": ").ifEmpty { "Episode" }
        episode_number = number?.toFloatOrNull() ?: -1f
    }

    private fun Document.findAnimeId(): String? = select("script").firstNotNullOfOrNull {
        regexId.find(it.data())?.groupValues?.get(1)
    } ?: selectFirst("#seasonContent")?.attr("data-season")

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()

        val streams = document.select("span[data-embed-id]").mapNotNull { span ->
            val url = span.attr("data-embed-id").substringAfter(":", "").decodeBase64()?.utf8()
                ?: return@mapNotNull null
            val server = serverName(url) ?: return@mapNotNull null
            val audio = when {
                span.closest(".player-sub") != null -> "(Sub)"
                span.closest(".player-dub") != null -> "(Dub)"
                else -> null
            }
            Hoster(hosterUrl = url, hosterName = listOfNotNull(server, audio).joinToString(" "))
        }

        val downloads = coroutineScope {
            document.select("section.download-section .download-section-item").flatMap { item ->
                val resolution = item.selectFirst(".download-section-item-res")?.text()
                item.select("a.download-section-item-link").map { link ->
                    async { downloadHoster(link.absUrl("href"), link.text(), resolution) }
                }
            }.awaitAll().filterNotNull()
        }

        val hidden = hiddenServers
        return (streams + downloads).filterNot { hoster ->
            hidden.any { hoster.hosterName.startsWith(it, ignoreCase = true) }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> = sortedWith(
        compareByDescending<Hoster> { it.isPreferredAudio() }
            .thenByDescending { it.isPreferredServer() },
    )

    private fun Hoster.isPreferredAudio() = hosterName.contains("($preferredAudio)", ignoreCase = true)

    private fun Hoster.isPreferredServer() = hosterName.startsWith(preferredServer, ignoreCase = true)

    private fun serverName(url: String): String? {
        val domain = url.toHttpUrlOrNull()?.host?.split('.')?.dropLast(1)?.lastOrNull() ?: return null
        return SERVERS.firstOrNull { it.equals(domain, ignoreCase = true) }
    }

    // =============================== Videos ===============================
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val pixelDrainExtractor by lazy { PixelDrainExtractor() }

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl

        val videos = when (serverName(url)) {
            "Voe" -> voeExtractor.videosFromUrl(url)
            "Uqload" -> uqloadExtractor.videosFromUrl(url)
            "PixelDrain" -> {
                val quality = PIXELDRAIN_QUALITY_REGEX.find(hoster.hosterName)?.value
                pixelDrainExtractor.videosFromUrl(url, quality?.let { "$it " }.orEmpty())
            }
            else -> emptyList()
        }

        val isPreferredHoster = hoster.isPreferredAudio() && hoster.isPreferredServer()
        return videos.sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(preferredQuality) }
                .thenBy { v ->
                    PREF_QUALITY_VALUES.indexOfFirst { v.videoTitle.contains(it) }
                        .let { if (it < 0) Int.MAX_VALUE else it }
                },
        ).mapIndexed { index, video ->
            video.copy(preferred = isPreferredHoster && index == 0)
        }
    }

    // The site's download page links to the file host through a redirect
    private suspend fun downloadHoster(url: String, label: String, resolution: String?): Hoster? {
        val goUrl = url.toHttpUrlOrNull()?.newBuilder()?.setQueryParameter("go", "1")?.build() ?: return null
        val fileUrl = try {
            noRedirectClient.get(goUrl, ensureSuccess = false).use { response ->
                response.header("Location")?.let { response.request.url.resolve(it)?.toString() }
            }
        } catch (_: IOException) {
            null
        } ?: return null
        val server = serverName(fileUrl) ?: return null
        val audio = downloadAudioRegex.find(label)?.value
        return Hoster(hosterUrl = fileUrl, hosterName = listOfNotNull(server, audio, resolution?.let { "- $it" }).joinToString(" "))
    }

    // ============================== Helpers ===============================
    private fun cleanSynopsis(raw: String?): String? = raw
        ?.replace(BR_REGEX, "\n")
        ?.let { Parser.unescapeEntities(it, false) }
        ?.replace(INLINE_TAG_REGEX, "")
        ?.trim()
        ?.takeIf(String::isNotBlank)

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TITLE_KEY,
            title = "Preferred Title Language",
            default = PREF_TITLE_DEFAULT,
            summary = "%s",
            entries = PREF_TITLE_ENTRIES,
            entryValues = PREF_TITLE_VALUES,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_VALUES,
        )

        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred Audio",
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
            entries = PREF_AUDIO_VALUES,
            entryValues = PREF_AUDIO_VALUES,
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )

        screen.addSetPreference(
            key = PREF_HIDE_HOSTERS_KEY,
            title = "Exclude Hosters",
            summary = "Select hosters to hide from the server list",
            entries = SERVERS,
            entryValues = SERVERS,
            default = emptySet(),
        )
    }

    companion object {
        private const val PREF_TITLE_KEY = "preferred_title_language"
        private const val PREF_TITLE_DEFAULT = "english"
        private val PREF_TITLE_ENTRIES = listOf("English", "Japanese", "Native")
        private val PREF_TITLE_VALUES = listOf("english", "japanese", "native")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480", "360")

        private const val PREF_AUDIO_KEY = "preferred_audio"
        private const val PREF_AUDIO_DEFAULT = "Sub"
        private val PREF_AUDIO_VALUES = listOf("Sub", "Dub")

        private val SERVERS = listOf("Voe", "Uqload", "PixelDrain")
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private const val PREF_HIDE_HOSTERS_KEY = "hidden_hosters"

        private val nonceRegex = Regex("""search_actions"\s*:\s*"(\w+)""")
        private val regexId = Regex("""current_(?:post_data_id|anime_id)\s*=\s*(\d+)""")
        private val watchEpisodeRegex = Regex("""(.+?)-episode-\d+(-[a-z-]+)?$""")
        private val animeShowUrlRegex = Regex("""https://[^'"]+?/anime-show/[^'"]+""")
        private val downloadAudioRegex = Regex("""\((?:Sub|Dub)\)""", RegexOption.IGNORE_CASE)
        private val titleCleanRegex = Regex(
            """\s*[-–—|]\s*AniHQ\b.*$|\(? *(?:All Episodes )?Watch(?: Anime Online| Online Free| Online)? *\)?\s*$""",
            RegexOption.IGNORE_CASE,
        )

        private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val INLINE_TAG_REGEX = Regex("</?(?:i|b|em|strong)>", RegexOption.IGNORE_CASE)

        private val INFO_SEPARATOR_REGEX = Regex("""\s*,\s*""")

        private val EPISODE_NUMBER_REGEX = Regex("""Episode\s+([\d.]+)$""")

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

        private val PIXELDRAIN_QUALITY_REGEX = Regex("""\d+p""")

        fun parseStatus(status: String?): Int {
            val s = status?.lowercase() ?: return SAnime.UNKNOWN
            return when {
                "not" in s || "upcoming" in s -> SAnime.UNKNOWN
                "releasing" in s || "airing" in s || "currently" in s -> SAnime.ONGOING
                "finished" in s || "completed" in s -> SAnime.COMPLETED
                "cancel" in s -> SAnime.CANCELLED
                "hiatus" in s -> SAnime.ON_HIATUS
                else -> SAnime.UNKNOWN
            }
        }
    }
}
