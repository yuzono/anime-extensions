package eu.kanade.tachiyomi.animeextension.de.aniworld

import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.de.aniworld.dto.SearchDto
import eu.kanade.tachiyomi.animeextension.de.aniworld.extractors.VidozaExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeSeasonUpdate
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AniWorld :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(DdosGuardInterceptor(network.client))

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/beliebte-animes", headers).useAsJsoup()

        val section = document.select("div.popular-page h2")
            .firstOrNull { it.text().contains("Meistgesehen", ignoreCase = true) }
            ?.parent()?.parent()

        val animes = (section ?: document)
            .select("a.show-card")
            .mapNotNull(::animeFromCard)
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/neue-episoden", headers).useAsJsoup()

        val animes = document.select("table.new-episodes-table tbody tr[data-kind]")
            .mapNotNull { row ->
                val link = row.selectFirst("td:nth-child(3) a[href^=/anime/]") ?: return@mapNotNull null
                val title = link.text().replace(INVISIBLE_CHARS_REGEX, "")
                    .takeIf { it.isNotEmpty() } ?: return@mapNotNull null

                SAnime.create().apply {
                    this.title = title
                    url = seriesPath(link.attr("href"))
                    fetch_type = FetchType.Seasons
                }
            }
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    private fun animeFromCard(card: Element): SAnime? {
        val img = card.selectFirst("img")
        val title = img?.attr("alt")?.takeIf { it.isNotEmpty() } ?: return null

        return SAnime.create().apply {
            this.title = title
            url = seriesPath(card.absUrl("href"))
            thumbnail_url = img.attr("abs:data-src").ifEmpty { img.attr("abs:src") }
            fetch_type = FetchType.Seasons
        }
    }
    private fun seriesPath(url: String): String = SERIES_PATH_REGEX.find(url)?.value ?: pathOf(url)
    private fun pathOf(url: String): String = url.toHttpUrlOrNull()?.encodedPath ?: url

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return AnimesPage(emptyList(), false)

        val searchUrl = "$baseUrl/api/search/suggest".toHttpUrl().newBuilder()
            .addQueryParameter("term", query.trim())
            .build()

        val response = client.get(searchUrl, headers).parseAs<SearchDto>()

        val animes = response.shows.map { show ->
            SAnime.create().apply {
                title = show.name
                url = seriesPath(show.url)
                thumbnail_url = show.poster?.takeIf { it.isNotBlank() }?.let { slug ->
                    "$baseUrl/media/images/channel/2x-thumb/$slug?format=webp"
                }
                fetch_type = FetchType.Seasons
            }
        }

        return AnimesPage(animes, hasNextPage = false)
    }

    // ======================= Series (details + seasons) ===================
    override suspend fun fetchAnimeSeasonUpdate(anime: SAnime, seasons: List<SAnime>, fetchDetails: Boolean, fetchSeasons: Boolean): SAnimeSeasonUpdate {
        if (!fetchDetails && !fetchSeasons) return SAnimeSeasonUpdate(anime, seasons)

        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()
        val series = animeDetailsFromDocument(document)

        val updatedAnime = if (fetchDetails) {
            series.apply {
                url = anime.url
                fetch_type = FetchType.Seasons
            }
        } else {
            anime
        }
        val updatedSeasons = if (fetchSeasons) parseSeasons(document, series) else seasons

        return SAnimeSeasonUpdate(updatedAnime, updatedSeasons)
    }

    private fun parseSeasons(document: Document, series: SAnime): List<SAnime> = document.select("#season-nav a.alphabet-link").mapNotNull { pill ->
        val href = pill.attr("abs:href").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val label = pill.text()
        val number = pill.attr("data-season-pill").toIntOrNull() ?: label.toIntOrNull()

        SAnime.create().apply {
            url = pathOf(href)
            title = when {
                number == 0 -> "${series.title} Filme"
                number != null -> "${series.title} Staffel $number"
                else -> "${series.title} $label"
            }
            thumbnail_url = series.thumbnail_url
            description = series.description
            genre = series.genre
            author = series.author
            status = series.status
            season_number = (number ?: 0).toDouble()
            fetch_type = FetchType.Episodes
            initialized = true
        }
    }

    // ======================= Season (details + episodes) ==================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            animeDetailsFromDocument(document).apply {
                url = anime.url
                fetch_type = FetchType.Episodes
                season_number = anime.season_number
                if (anime.title.isNotEmpty()) title = anime.title
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) parseEpisodes(document) else episodes

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun animeDetailsFromDocument(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.series-hero__title")!!.text()

        thumbnail_url = document.selectFirst(".series-hero__poster img")?.let { img ->
            img.attr("abs:data-src").ifEmpty { img.attr("abs:src") }
        }

        genre = document.select(".series-hero__genres a.series-genre-tag")
            .joinToString { it.text() }

        description = document.selectFirst("[data-desc-body]")?.text()

        author = document.select("li.series-group")
            .firstOrNull { it.selectFirst("strong")?.text()?.startsWith("Produzent") == true }
            ?.select("a")
            ?.joinToString { it.text() }

        status = SAnime.UNKNOWN
    }

    private fun parseEpisodes(document: Document): List<SEpisode> = document
        .select("table.episode-table tbody tr.episode-row")
        .mapNotNull { runCatching { episodeFromRow(it) }.getOrNull() }
        .reversed()

    private fun episodeFromRow(row: Element): SEpisode? {
        val rawUrl = ONCLICK_URL_REGEX.find(row.attr("onclick"))?.groupValues?.get(1)
            ?: row.selectFirst("a[href*=/episode-]")?.absUrl("href")?.takeIf { it.isNotEmpty() }
            ?: return null
        val path = pathOf(rawUrl)

        val num = row.selectFirst("th.episode-number-cell")?.text().orEmpty()
        val title = row.selectFirst("strong.episode-title-ger")?.text()?.takeIf { it.isNotEmpty() }
            ?: row.selectFirst("span.episode-title-eng")?.text().orEmpty()

        return SEpisode.create().apply {
            url = path
            episode_number = num.toFloatOrNull() ?: 1f
            name = buildString {
                if (path.contains("/staffel-0/")) {
                    append("Film $num")
                } else {
                    append("Staffel ${path.substringAfter("staffel-").substringBefore("/episode")} Folge $num")
                }
                if (title.isNotEmpty()) append(" : $title")
            }
        }
    }

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode)
        val document = client.get(episodeUrl, headers).useAsJsoup()
        val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
        val allowedHosters = PREF_HOSTER_NAMES - excludedHosters

        return document.select("button.hb-host-item[data-play-url]").mapNotNull { button ->
            val provider = button.attr("data-provider-name")
            val matchedHoster = allowedHosters
                .firstOrNull { provider.contains(it, ignoreCase = true) }
                ?: return@mapNotNull null
            val language = getLanguage(button.attr("data-language-id"))

            Hoster(
                hosterUrl = button.attr("abs:data-play-url"),
                hosterName = "$matchedHoster ($language)",
                internalData = listOf(matchedHoster, language, episodeUrl, csrfToken)
                    .joinToString(INTERNAL_DATA_SEPARATOR),
            )
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> = sortedWith(
        compareByDescending<Hoster> { it.hosterName.contains(preferredLang, true) }
            .thenByDescending { it.hosterName.contains(preferredHoster, true) },
    )

    // ============================== Videos ================================
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val vidozaExtractor by lazy { VidozaExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidmolyExtractor by lazy { VidMolyExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split(INTERNAL_DATA_SEPARATOR, limit = 4)
        val matchedHoster = parts[0]
        val language = parts.getOrElse(1) { "?" }
        val episodeUrl = parts.getOrElse(2) { "$baseUrl/" }
        val csrfToken = parts.getOrElse(3) { "" }

        val url = resolveHosterUrl(hoster.hosterUrl, episodeUrl, csrfToken)

        return when (matchedHoster) {
            NAME_VOE -> voeExtractor.videosFromUrl(url, "($language) ")
            NAME_DOOD -> doodExtractor.videoFromUrl(url, "($language)", false)?.let(::listOf)
            NAME_STAPE -> streamTapeExtractor.videoFromUrl(url, "($language) $NAME_STAPE")?.let(::listOf)
            NAME_VIZ -> vidozaExtractor.videoFromUrl(url, "($language) $NAME_VIZ")?.let(::listOf)
            NAME_FILEMOON -> filemoonExtractor.videosFromUrl(url, "($language) $NAME_FILEMOON ", headers)
            NAME_VIDMOLY -> vidmolyExtractor.videosFromUrl(url, "($language)")
            else -> null
        } ?: emptyList()
    }

    private suspend fun resolveHosterUrl(playUrl: String, episodeUrl: String, csrfToken: String): String {
        val siteHost = baseUrl.toHttpUrl().host
        val pageHeaders = headers.newBuilder().add("Referer", episodeUrl).build()

        val viaGet = client.get(playUrl, pageHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.request.url }
        if (viaGet.host != siteHost) return viaGet.toString()

        val token = playUrl.toHttpUrl().queryParameter("t")
        if (!token.isNullOrEmpty() && csrfToken.isNotEmpty()) {
            val form = FormBody.Builder()
                .add("_token", csrfToken)
                .add("t", token)
                .build()
            val postHeaders = pageHeaders.newBuilder().add("Origin", baseUrl).build()
            val viaPost = client.post("$baseUrl/r", postHeaders, form, ensureSuccess = false)
                .use { it.request.url }
            if (viaPost.host != siteHost) return viaPost.toString()
        }

        throw Exception("Could not resolve the hoster link (the site may require a captcha)")
    }

    private fun getLanguage(langId: String) = LANGS[langId] ?: "?"

    override fun List<Video>.sortVideos() = sortedWith(
        compareByDescending<Video> { it.videoTitle.contains(preferredHoster, true) }
            .thenByDescending { it.videoTitle.contains(preferredLang, true) },
    )

    // ============================== Preferences ===========================
    private val preferredLang by preferences.delegate(PREF_LANG_KEY, PREF_LANG_DEFAULT)
    private val preferredHosterPref by preferences.delegate(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)
    private val preferredHoster
        get() = preferredHosterPref.takeIf { it in PREF_HOSTER_NAMES } ?: PREF_HOSTER_DEFAULT
    private val excludedHosters by preferences.delegate(PREF_EXCLUDED_HOSTERS_KEY, emptySet<String>())

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANG_KEY,
            title = "Bevorzugte Sprache",
            entries = PREF_LANGS,
            entryValues = PREF_LANGS,
            default = PREF_LANG_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Bevorzugter Hoster",
            entries = PREF_HOSTER_NAMES,
            entryValues = PREF_HOSTER_NAMES,
            default = PREF_HOSTER_DEFAULT,
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_EXCLUDED_HOSTERS_KEY,
            title = "Ausgeschlossene Hoster",
            entries = PREF_HOSTER_NAMES,
            entryValues = PREF_HOSTER_NAMES,
            default = emptySet(),
            summary = "Wählen Sie die Hoster aus, die Sie nicht wünschen.",
        )
    }

    companion object {
        private val SERIES_PATH_REGEX = Regex("""/anime/(?:stream/)?[^/?#]+""")
        private val ONCLICK_URL_REGEX = Regex("""window\.location='([^']+)'""")

        private val INVISIBLE_CHARS_REGEX = Regex("[\\u200B-\\u200D\\uFEFF]")

        private const val INTERNAL_DATA_SEPARATOR = "|"

        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_EXCLUDED_HOSTERS_KEY = "excluded_hosters"
        private const val NAME_DOOD = "Doodstream"
        private const val NAME_STAPE = "Streamtape"
        private const val NAME_VOE = "VOE"
        private const val NAME_VIZ = "Vidoza"
        private const val NAME_FILEMOON = "Filemoon"
        private const val NAME_VIDMOLY = "Vidmoly"

        private val PREF_HOSTER_NAMES = listOf(NAME_VOE, NAME_DOOD, NAME_STAPE, NAME_VIZ, NAME_FILEMOON, NAME_VIDMOLY)
        private val PREF_HOSTER_DEFAULT = PREF_HOSTER_NAMES.first()

        private const val PREF_LANG_KEY = "preferred_lang"
        private val LANGS = mapOf(
            "3" to "Deutscher Sub",
            "1" to "Deutscher Dub",
            "2" to "Englischer Sub",
        )
        private val PREF_LANGS = LANGS.values.toList()
        private val PREF_LANG_DEFAULT = PREF_LANGS.first()
    }
}
