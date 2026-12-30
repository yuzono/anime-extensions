package eu.kanade.tachiyomi.animeextension.de.serienstream

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Serienstream :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(DdosGuardInterceptor(network.client))

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/beliebte-serien", headers).useAsJsoup()

        // "Meistgesehen" holds only a dozen entries, so the rest of the page (new seasons, top lists per genre) follows.
        val mostWatched = document.select("h2")
            .firstOrNull { it.text().contains("Meistgesehen", ignoreCase = true) }
            ?.parent()?.parent()
            ?.select("a.show-card")
            .orEmpty()

        val animes = (mostWatched + document.select("a.show-card"))
            .mapNotNull(::animeFromCard)
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/neue-episoden", headers).useAsJsoup()

        val animes = document.select("table.new-episodes-table tbody tr a[href^=/serie/]")
            .mapNotNull { link ->
                val title = link.text().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                SAnime.create().apply {
                    this.title = title
                    url = seriesPath(link.attr("href"))
                }
            }
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        val url = when {
            query.isNotBlank() -> "$baseUrl/suche".toHttpUrl().newBuilder()
                .addQueryParameter("term", query.trim())
            genre.isNotEmpty() -> "$baseUrl/genre/$genre".toHttpUrl().newBuilder()
            else -> return getPopularAnime(page)
        }.apply { if (page > 1) addQueryParameter("page", page.toString()) }.build()

        val document = client.get(url, headers).useAsJsoup()

        // The search page lists every result twice (the "all" and "shows" tabs), so only read the shows tab.
        val cards = if (query.isNotBlank()) {
            document.select("div.results-group[data-group=shows] a.show-cover")
        } else {
            document.select("a.show-card")
        }
        val animes = cards.mapNotNull(::animeFromCard).distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = document.selectFirst("a.page-link[rel=next]") != null)
    }

    override fun getFilterList() = getSerienstreamFilters()

    private fun animeFromCard(card: Element): SAnime? {
        val img = card.selectFirst("img")
        val title = img?.attr("alt")?.takeIf { it.isNotEmpty() } ?: return null
        val href = card.absUrl("href").takeIf { it.isNotEmpty() } ?: return null

        return SAnime.create().apply {
            this.title = title
            url = seriesPath(href)
            thumbnail_url = imageUrl(img)
        }
    }

    // ========================= Details & episodes =========================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()

        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsFromDocument(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) fetchAllEpisodes(document) else episodes,
        )
    }

    private fun animeDetailsFromDocument(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst("div.show-cover-mobile img")?.let(::imageUrl)
        genre = seriesGroup(document, "Genre").joinToString().takeIf { it.isNotEmpty() }
        author = seriesGroup(document, "Produzent").joinToString().takeIf { it.isNotEmpty() }
        artist = seriesGroup(document, "Regisseur").joinToString().takeIf { it.isNotEmpty() }
        status = parseStatus(document)
        description = buildString {
            document.selectFirst("div.series-description .description-text")?.text()?.let(::append)
            val cast = seriesGroup(document, "Besetzung")
            if (cast.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Besetzung: ${cast.joinToString()}")
            }
            val countries = seriesGroup(document, "Land")
            if (countries.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("Land: ${countries.joinToString()}")
            }
        }.takeIf { it.isNotEmpty() }
    }

    private fun seriesGroup(document: Document, label: String): List<String> = document.select("li.series-group")
        .firstOrNull { it.selectFirst("strong")?.text()?.startsWith(label) == true }
        ?.select("a")
        ?.map { it.text() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

    private fun parseStatus(document: Document): Int {
        val years = document.selectFirst("h1 + p.text-muted")?.text() ?: return SAnime.UNKNOWN
        val range = YEAR_RANGE_REGEX.find(years) ?: return SAnime.UNKNOWN
        return if (range.groupValues[2] == "NA") SAnime.ONGOING else SAnime.COMPLETED
    }

    /** The series page shows the first season only, so the other seasons are fetched from their own pages. */
    private suspend fun fetchAllEpisodes(document: Document): List<SEpisode> {
        val seasonLinks = document.select("#season-nav a[data-season-pill]")
        if (seasonLinks.isEmpty()) return parseEpisodes(document).reversed()

        val semaphore = Semaphore(SEASON_CONCURRENCY)
        return seasonLinks.parallelMap { link ->
            if (link.hasClass("bg-primary")) {
                parseEpisodes(document)
            } else {
                semaphore.withPermit {
                    parseEpisodes(client.get(link.absUrl("href"), headers).useAsJsoup())
                }
            }
        }.flatten().reversed()
    }

    private fun parseEpisodes(document: Document): List<SEpisode> = document
        .select("table.episode-table tbody tr.episode-row")
        .mapNotNull(::episodeFromRow)

    private fun episodeFromRow(row: Element): SEpisode? {
        val rawUrl = ONCLICK_URL_REGEX.find(row.attr("onclick"))?.groupValues?.get(1)
            ?: row.selectFirst("a[href*=/episode-]")?.attr("href")
            ?: return null
        val path = pathOf(rawUrl)
        val season = SEASON_REGEX.find(path)?.groupValues?.get(1) ?: "1"

        val number = row.selectFirst("th.episode-number-cell")?.text()
            ?.takeIf { it.isNotEmpty() }
            ?: EPISODE_REGEX.find(path)?.groupValues?.get(1)
            ?: return null
        val title = row.selectFirst("strong.episode-title-ger")?.text()?.takeIf { it.isNotEmpty() }
            ?: row.selectFirst("span.episode-title-eng")?.text().orEmpty()

        return SEpisode.create().apply {
            url = path
            episode_number = number.toFloatOrNull() ?: 1f
            name = buildString {
                if (season == "0") append("Film $number") else append("Staffel $season Folge $number")
                if (title.isNotEmpty()) append(" : $title")
            }
        }
    }

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode)
        // The play links carry tokens tied to the current session, so they must not come from the cache.
        val document = client.get(episodeUrl, headers, CacheControl.FORCE_NETWORK).useAsJsoup()
        val selection = hosterSelection

        return document.select("button[data-play-url]").mapNotNull { button ->
            val playUrl = button.absUrl("data-play-url").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val provider = button.attr("data-provider-name").trim()
            val knownHoster = HOSTER_NAMES.firstOrNull { provider.contains(it, ignoreCase = true) }
            if (knownHoster != null && selection.isNotEmpty() && knownHoster !in selection) return@mapNotNull null

            val language = LANGUAGES[button.attr("data-language-id")]?.label
                ?: button.attr("data-language-label").trim()

            Hoster(
                hosterUrl = playUrl,
                hosterName = "${knownHoster ?: provider.ifEmpty { "Hoster" }} ($language)",
                internalData = listOf(knownHoster.orEmpty(), language, episodeUrl).joinToString(INTERNAL_DATA_SEPARATOR),
            )
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferredLanguageLabel
        val hoster = preferredHosterName
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.endsWith("($language)") }
                .thenByDescending { it.hosterName.startsWith(hoster, ignoreCase = true) },
        )
    }

    // =============================== Videos ===============================
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val (knownHoster, language, episodeUrl) = hoster.internalData.split(INTERNAL_DATA_SEPARATOR, limit = 3)
        val url = resolvePlayUrl(hoster.hosterUrl, episodeUrl) ?: return emptyList()
        val host = url.toHttpUrlOrNull()?.host.orEmpty()

        val hosterName = knownHoster.ifEmpty {
            when {
                "voe" in host -> NAME_VOE
                DOOD_HOSTS.any { it in host } -> NAME_DOOD
                "streamtape" in host -> NAME_STAPE
                else -> ""
            }
        }
        val selection = hosterSelection
        if (hosterName.isNotEmpty() && selection.isNotEmpty() && hosterName !in selection) return emptyList()

        return when (hosterName) {
            NAME_VOE -> voeExtractor.videosFromUrl(url, "($language) ")
            NAME_DOOD -> doodExtractor.videosFromUrl(url, "($language)")
            NAME_STAPE -> streamTapeExtractor.videosFromUrl(url, "($language) $NAME_STAPE")
            else -> emptyList()
        }
    }

    /**
     * The play url redirects to the hoster once the site's player check (Turnstile and Altcha) has been passed in
     * this session. Otherwise it stays on the site, and only the WebView can pass the check. A removed link answers
     * 404 or 410 and gives null. A link that already points off the site is the hoster itself, so the episode page
     * is not sent to it as Referer.
     */
    private suspend fun resolvePlayUrl(playUrl: String, episodeUrl: String): String? {
        val siteHost = baseUrl.toHttpUrl().host
        val playHttpUrl = playUrl.toHttpUrlOrNull() ?: return null
        if (playHttpUrl.host != siteHost) return playUrl
        val pageHeaders = headers.newBuilder().set("Referer", episodeUrl).build()
        val refreshUrl = client.get(playHttpUrl, pageHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            if (response.code == 404 || response.code == 410) return null
            val finalUrl = response.request.url
            if (finalUrl.host != siteHost) return finalUrl.toString()
            META_REFRESH_REGEX.find(response.body.string())?.groupValues?.get(1)
        }
        refreshUrl?.toHttpUrlOrNull()?.takeIf { it.host != siteHost }?.let { return it.toString() }

        throw Exception("Sicherheitsabfrage nötig: Episode in WebView öffnen, die Abfrage bestätigen und es erneut versuchen")
    }

    // ============================== Utilities =============================
    private fun imageUrl(img: Element): String? = sequenceOf("data-src", "src")
        .map { img.absUrl(it) }
        .firstOrNull { it.startsWith("http") }

    private fun seriesPath(url: String): String = SERIES_PATH_REGEX.find(pathOf(url))?.value ?: pathOf(url)

    private fun pathOf(url: String): String = (url.toHttpUrlOrNull() ?: (baseUrl + url).toHttpUrlOrNull())?.encodedPath ?: url

    // ============================= Preferences ============================
    private val preferredLanguage by preferences.delegate(PREF_LANG_KEY, PREF_LANG_DEFAULT)
    private val preferredLanguageLabel
        get() = LANGUAGES.values.firstOrNull { it.prefValue == preferredLanguage }?.label
            ?: LANGUAGES.getValue(PREF_LANG_DEFAULT_ID).label

    private val preferredHosterPref by preferences.delegate(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)
    private val preferredHosterName
        get() = HOSTER_URLS.indexOf(preferredHosterPref).takeIf { it >= 0 }?.let(HOSTER_NAMES::get) ?: NAME_VOE

    private val hosterSelection by preferences.delegate(PREF_HOSTER_SELECTION_KEY, HOSTER_NAMES.toSet())

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANG_KEY,
            title = "Bevorzugte Sprache",
            entries = LANGUAGES.values.map { it.label },
            entryValues = LANGUAGES.values.map { it.prefValue },
            default = PREF_LANG_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Standard-Hoster",
            entries = HOSTER_NAMES,
            entryValues = HOSTER_URLS,
            default = PREF_HOSTER_DEFAULT,
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_HOSTER_SELECTION_KEY,
            title = "Hoster auswählen",
            summary = "Nicht ausgewählte Hoster werden ausgeblendet.",
            entries = HOSTER_NAMES,
            entryValues = HOSTER_NAMES,
            default = HOSTER_NAMES.toSet(),
        )
    }

    private class Language(val label: String, val prefValue: String)

    companion object {
        private val SERIES_PATH_REGEX = Regex("""^/serie/(?:stream/)?[^/?#]+""")
        private val SEASON_REGEX = Regex("""/staffel-(\d+)""")
        private val EPISODE_REGEX = Regex("""/episode-(\d+)""")
        private val META_REFRESH_REGEX = Regex("""url='([^']+)'""", RegexOption.IGNORE_CASE)
        private val ONCLICK_URL_REGEX = Regex("""window\.location='([^']+)'""")
        private val YEAR_RANGE_REGEX = Regex("""((?:19|20)\d{2})\s*[-–]\s*((?:19|20)\d{2}|NA)""")

        private const val SEASON_CONCURRENCY = 4
        private const val INTERNAL_DATA_SEPARATOR = "|"

        private const val NAME_VOE = "VOE"
        private const val NAME_DOOD = "Doodstream"
        private const val NAME_STAPE = "Streamtape"
        private val DOOD_HOSTS = listOf("dood", "d000d", "d0000d", "ds2play", "dsvplay", "myvidplay", "vidply")

        // Stored values are the hoster urls of earlier versions, kept so existing settings still apply.
        private val HOSTER_NAMES = listOf(NAME_VOE, NAME_DOOD, NAME_STAPE)
        private val HOSTER_URLS = listOf("https://voe", "https://dood", "https://streamtape.com")

        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "https://voe"
        private const val PREF_HOSTER_SELECTION_KEY = "hoster_selection"

        // Keyed by the site's data-language-id. The stored values are those of earlier versions.
        private val LANGUAGES = linkedMapOf(
            "1" to Language("Deutsch", "Deutscher Dub"),
            "3" to Language("Deutscher Sub", "Deutscher Sub"),
            "2" to Language("Englisch", "Englischer Sub"),
        )
        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_DEFAULT_ID = "1"
        private const val PREF_LANG_DEFAULT = "Deutscher Dub"
    }
}
