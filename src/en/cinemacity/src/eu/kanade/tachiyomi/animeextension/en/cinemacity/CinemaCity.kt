package eu.kanade.tachiyomi.animeextension.en.cinemacity

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class CinemaCity :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("sort=news_read/order=desc", page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("sort=date/order=desc", page)

    private suspend fun browse(sort: String, page: Int): AnimesPage {
        val url = if (page > 1) "$baseUrl/f/$sort/page/$page/" else "$baseUrl/f/$sort/"
        return client.get(url).use { it.asJsoup().toAnimesPage(page) }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val body = FormBody.Builder()
                .add("do", "search")
                .add("subaction", "search")
                .add("search_start", page.toString())
                .add("story", query)
                .build()
            return client.post("$baseUrl/index.php?do=search", body, ensureSuccess = false).use { response ->
                if (response.code == 403 && response.header("cf-mitigated") == null) throw Exception(SEARCH_SIGN_IN_MESSAGE)
                if (!response.isSuccessful) throw Exception("HTTP error ${response.code}")
                response.asJsoup().toAnimesPage(page)
            }
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected ?: "movies"
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected.orEmpty()
        val quality = filters.firstInstanceOrNull<QualityFilter>()?.selected.orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.selected.orEmpty()
        val year = filters.firstInstanceOrNull<YearFilter>()?.state?.filter { it.isDigit() }.orEmpty()
        val genres = filters.firstInstanceOrNull<GenreGroup>()?.state.orEmpty()
            .filter { it.state }
            .joinToString(",") { it.slug }

        val url = if (listOf(sort, quality, status, year, genres).all { it.isEmpty() }) {
            if (page > 1) "$baseUrl/$type/page/$page/" else "$baseUrl/$type/"
        } else {
            buildString {
                append("$baseUrl/f/cat=${if (type == "tv-series") "2" else "1"}/")
                if (genres.isNotEmpty()) append("genre=$genres/")
                if (year.isNotEmpty()) append("year=$year/")
                if (sort.isNotEmpty()) append("$sort/")
                if (quality.isNotEmpty()) append("quality=$quality/")
                if (status.isNotEmpty()) append("status=$status/")
                if (page > 1) append("page/$page/")
            }
        }
        return client.get(url).use { it.asJsoup().toAnimesPage(page) }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
        YearFilter(),
        QualityFilter(),
        StatusFilter(),
        GenreGroup(),
    )

    private fun Document.toAnimesPage(page: Int): AnimesPage {
        val content = selectFirst("#dle-content, .dle-content") ?: this
        val items = content.select(ITEM_SELECTOR).ifEmpty { content.select(LINK_SELECTOR) }

        val animes = items.mapNotNull { element ->
            val link = if (element.tagName() == "a") element else element.selectFirst(LINK_SELECTOR)
            val href = link?.absUrl("href")?.takeIf { it.endsWith(".html") } ?: return@mapNotNull null
            val image = element.selectFirst("img") ?: element.parent()?.selectFirst("img")
            // The card links its thumbnail to the full-size poster
            val poster = element.selectFirst(".dar-short_bg a[href]")?.absUrl("href")?.takeIf { IMAGE_REGEX.containsMatchIn(it) }
            val title = link.text().ifEmpty { image?.attr("alt").orEmpty() }
            if (title.isEmpty()) return@mapNotNull null

            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = poster ?: image?.imageUrl()
            }
        }.distinctBy { it.url }

        val next = page + 1
        val hasNextPage = selectFirst("a[href*=\"/page/$next/\"], a[onclick*=\"list_submit($next)\"]") != null ||
            select(".navigation a, .pagination a").any { it.text() == ">" || it.text().contains("Next", ignoreCase = true) }

        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }.ifEmpty { null }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        // Not cached: the page changes once the user signs in
        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val newEpisodes = if (fetchEpisodes) {
            val items = document.playerItems()
            when {
                items.isNotEmpty() -> items.toEpisodes(anime)
                !document.isPlayerLocked() -> emptyList()
                // Animiru asks for both at once: keep the details instead of failing the whole update
                fetchDetails -> episodes
                else -> throw Exception(SIGN_IN_MESSAGE)
            }
        } else {
            episodes
        }
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toDetails(anime) else anime,
            episodes = newEpisodes,
        )
    }

    private fun Document.toDetails(anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = anime.title
        thumbnail_url = anime.thumbnail_url
            ?: selectFirst("meta[property=og:image]")?.absUrl("content")?.ifEmpty { null }
        description = selectFirst("#about .ta-full_text1")?.text()?.ifEmpty { null }
            ?: selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }
        genre = select("#about a[href*=\"/genre/\"]").joinToString { it.text() }.ifEmpty { null }
        author = select("#persons a[href*=\"/director/\"]").joinToString { it.text() }.ifEmpty { null }
        status = when (selectFirst("#about a[href*=\"/status/\"]")?.text()?.lowercase()) {
            "ongoing" -> SAnime.ONGOING
            "ended" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun List<PlayerItem>.toEpisodes(anime: SAnime): List<SEpisode> {
        var number = 0
        val seasonKeys = seasonKeys()
        return flatMapIndexed { position, item ->
            val folder = item.folder
            when {
                folder != null -> folder.mapIndexed { index, episode ->
                    SEpisode.create().apply {
                        url = "${anime.url}#${seasonKeys[position]}-${index + 1}"
                        name = "${item.title} ${episode.title.ifEmpty { "Episode ${index + 1}" }}".trim()
                        episode_number = (++number).toFloat()
                    }
                }

                !item.file.isNullOrBlank() -> listOf(
                    SEpisode.create().apply {
                        url = "${anime.url}#$MOVIE_KEY"
                        name = anime.title
                        episode_number = 1F
                    },
                )

                else -> emptyList()
            }
        }.distinctBy { it.url }.reversed()
    }

    /** The site only fills in the player for signed-in users. */
    private fun Document.isPlayerLocked() = selectFirst(".cc-player-login-overlay") != null

    /** Decodes the Playerjs setups that the page hides in `eval(atob("…"))` scripts. */
    private fun Document.playerItems(): List<PlayerItem> {
        val html = outerHtml()
        val items = ATOB_REGEX.findAll(html).flatMap { match ->
            val script = runCatching { String(Base64.decode(match.groupValues[2], Base64.DEFAULT)) }.getOrNull()
            val file = script?.stringValue(FILE_KEY_REGEX)
            when {
                script == null || file == null -> emptyList()
                file.trimStart().removePrefix("[").trimStart().startsWith("{") ->
                    runCatching { file.parseAs<List<PlayerItem>>() }.getOrDefault(emptyList())

                else -> listOf(PlayerItem(file = file, subtitle = script.stringValue(SUBTITLE_KEY_REGEX)))
            }
        }.toList()

        return items.ifEmpty {
            // Serialising the page escapes the `&` of urls in attributes
            listOfNotNull(M3U8_REGEX.find(html)?.value?.let { PlayerItem(file = it.replace("&amp;", "&")) })
        }
    }

    /** Decodes the escapes of a JavaScript string literal, as the browser does before Playerjs reads it. */
    private fun String.decodeJs(): String {
        if ('\\' !in this) return this
        val source = this
        return buildString {
            var index = 0
            while (index < source.length) {
                val char = source[index++]
                if (char != '\\' || index == source.length) {
                    append(char)
                    continue
                }
                when (val escape = source[index++]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    'b' -> append('\b')
                    'f' -> append(Char(12))
                    'v' -> append(Char(11))
                    '0' -> append(Char(0))
                    'x', 'u' -> {
                        val length = if (escape == 'x') 2 else 4
                        val code = source.substring(index, minOf(index + length, source.length)).takeIf { it.length == length }?.toIntOrNull(16)
                        if (code == null) {
                            append(escape)
                        } else {
                            append(Char(code))
                            index += length
                        }
                    }
                    '\n' -> Unit
                    else -> append(escape)
                }
            }
        }
    }

    /**
     * The decoded string value of a Playerjs setting, such as `file` (a playlist as JSON, or the
     * streams of a single video). The literal ends at the first quote that isn't escaped.
     */
    private fun String.stringValue(key: Regex): String? {
        val match = key.find(this) ?: return null
        val quote = match.groupValues[1].single()
        val start = match.range.last + 1
        var index = start
        while (index < length) {
            when (this[index]) {
                '\\' -> index += 2
                quote -> return substring(start, index).decodeJs().ifEmpty { null }
                else -> index++
            }
        }
        return null
    }

    /**
     * Seasons are keyed by title, which survives reordering, or by position when the title is
     * blank or shared. The prefixes keep the two kinds apart.
     */
    private fun List<PlayerItem>.seasonKeys(): List<String> {
        val titles = map { season -> season.title.filterNot { it.isWhitespace() } }
        return titles.mapIndexed { position, title ->
            if (title.isEmpty() || titles.count { it == title } > 1) "p${position + 1}" else "s$title"
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val key = episode.url.substringAfter('#', "")
        val document = client.get(baseUrl + episode.url.substringBefore('#'), CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val items = document.playerItems()
        if (items.isEmpty() && document.isPlayerLocked()) throw Exception(SIGN_IN_MESSAGE)

        val sources = if (key == MOVIE_KEY) {
            items.filter { it.folder == null }
        } else {
            val seasonKeys = items.seasonKeys()
            items.flatMapIndexed { position, season ->
                season.folder.orEmpty().filterIndexed { index, _ -> "${seasonKeys[position]}-${index + 1}" == key }
                    .map { PlayerItem(file = it.file, subtitle = it.subtitle ?: season.subtitle) }
            }
        }

        return sources.mapNotNull { item ->
            val file = item.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Hoster(
                hosterName = item.title.ifEmpty { name },
                internalData = HosterData(file, item.subtitle.orEmpty()).toJsonString(),
            )
        }.distinctBy { it.internalData }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val subtitles = parseSubtitles(data.subtitle)
        val base = baseUrl.toHttpUrl()
        // A single stream, or one per quality: `[1080p]url,[720p]url`
        return data.file.labelledEntries().flatMap { (label, path) ->
            val url = base.resolve(path)?.toString() ?: return@flatMap emptyList()
            val title = if (label.isEmpty()) hoster.hosterName else "${hoster.hosterName} - $label"
            if (".m3u8" in url) {
                playlistUtils.extractFromHls(
                    playlistUrl = url,
                    referer = "$baseUrl/",
                    masterHeaders = headers,
                    videoHeaders = headers,
                    videoNameGen = { quality -> "$title - $quality" },
                    subtitleList = subtitles,
                )
            } else {
                listOf(
                    Video(
                        videoUrl = url,
                        videoTitle = title,
                        resolution = label.filter { it.isDigit() }.toIntOrNull(),
                        headers = headers,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }
    }

    /** Parses a Playerjs subtitle list: `[Label]url,[Label]url`. */
    private fun parseSubtitles(raw: String): List<Track> {
        if (raw.isBlank()) return emptyList()
        val base = baseUrl.toHttpUrl()
        return raw.labelledEntries().mapNotNull { (label, path) ->
            val url = base.resolve(path)?.toString() ?: return@mapNotNull null
            Track(url, label.ifEmpty { "Subtitle" })
        }
    }

    /** Splits a Playerjs list into (label, url) pairs; an unlabelled value is a single url, commas included. */
    private fun String.labelledEntries(): List<Pair<String, String>> {
        val value = trim()
        if (!value.startsWith('[')) return listOfNotNull(value.ifEmpty { null }?.let { "" to it })
        return value.split(LABEL_SPLIT_REGEX).mapNotNull { part ->
            val entry = part.trim()
            val path = entry.substringAfter(']').trim().ifEmpty { return@mapNotNull null }
            entry.substringBefore(']').removePrefix("[").trim() to path
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val ITEM_SELECTOR = "div[class*=\"dar-short_item\"], div[class*=\"short-story\"], div[class*=\"_item\"]"
        private const val LINK_SELECTOR = "a[href*=\"/movies/\"], a[href*=\"/tv-series/\"]"

        private const val MOVIE_KEY = "movie"

        private const val SIGN_IN_MESSAGE = "Sign in to CinemaCity in WebView to watch"
        private const val SEARCH_SIGN_IN_MESSAGE = "Sign in to CinemaCity in WebView to search"
        private val LABEL_SPLIT_REGEX = Regex(""",\s*(?=\[)""")
        private val IMAGE_REGEX = Regex("""\.(?:webp|jpe?g|png|gif)$""", RegexOption.IGNORE_CASE)

        private val ATOB_REGEX = Regex("""eval\(atob\((["'])([^"']+)\1\)\)""")
        private val M3U8_REGEX = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""")
        private val FILE_KEY_REGEX = Regex("""(?<![\w$])["']?file["']?\s*:\s*(["'])""")
        private val SUBTITLE_KEY_REGEX = Regex("""(?<![\w$])["']?subtitle["']?\s*:\s*(["'])""")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")
    }
}
