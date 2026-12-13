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
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AniWorld :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/beliebte-animes", headers).useAsJsoup()

        val section = document.select("div.popular-page h2")
            .firstOrNull { it.text().contains("Meistgesehen", ignoreCase = true) }
            ?.parent()?.parent()

        val animes = (section ?: document)
            .select("a.show-card")
            .map(::animeFromCard)
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/neue-episoden", headers).useAsJsoup()

        val animes = document
            .select("table.new-episodes-table tbody tr[data-kind] a[href^=/anime/]")
            .map { link ->
                SAnime.create().apply {
                    url = seriesPath(link.attr("href"))
                    title = link.text().replace(INVISIBLE_CHARS_REGEX, "").trim()
                    fetch_type = FetchType.Seasons
                }
            }
            .distinctBy { it.url }

        return AnimesPage(animes, hasNextPage = false)
    }

    private fun animeFromCard(card: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(card.attr("abs:href"))
        url = seriesPath(url)
        val img = card.selectFirst("img")
        title = img?.attr("alt").orEmpty()
        thumbnail_url = img?.let { it.attr("abs:data-src").ifEmpty { it.attr("abs:src") } }
        fetch_type = FetchType.Seasons
    }


    private fun seriesPath(path: String): String = SERIES_PATH_REGEX.find(path)?.value ?: path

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
    override suspend fun fetchAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            animeDetailsFromDocument(document).apply {
                url = anime.url
                fetch_type = FetchType.Seasons
            }
        } else {
            anime
        }
        val updatedSeasons = if (fetchSeasons) parseSeasons(document) else seasons

        return SAnimeSeasonUpdate(updatedAnime, updatedSeasons)
    }

    private fun parseSeasons(document: Document): List<SAnime> {
        val series = animeDetailsFromDocument(document)

        return document.select("#season-nav a.alphabet-link").mapNotNull { pill ->
            val href = pill.attr("abs:href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = pill.text().trim()
            val number = pill.attr("data-season-pill").toIntOrNull() ?: label.toIntOrNull()

            SAnime.create().apply {
                setUrlWithoutDomain(href)
                title = when {
                    number == 0 -> "Filme"
                    number != null -> "Staffel $number"
                    else -> label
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
    }

    // ======================= Season (details + episodes) ==================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            animeDetailsFromDocument(document).apply {
                url = anime.url
                fetch_type = FetchType.Episodes
                if (anime.title.isNotBlank()) title = anime.title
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
        val url = ONCLICK_URL_REGEX.find(row.attr("onclick"))?.groupValues?.get(1) ?: return null
        val num = row.selectFirst("th.episode-number-cell")?.text()?.trim().orEmpty()
        val name = row.selectFirst("strong.episode-title-ger")?.text()?.takeIf { it.isNotBlank() }
            ?: row.selectFirst("span.episode-title-eng")?.text().orEmpty()

        return SEpisode.create().apply {
            this.url = url
            episode_number = num.toFloatOrNull() ?: 0f
            this.name = if (url.contains("/staffel-0/")) {
                "Film $num : $name"
            } else {
                val season = url.substringAfter("staffel-").substringBefore("/episode")
                "Staffel $season Folge $num : $name"
            }
        }
    }

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), headers).useAsJsoup()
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
                internalData = "$matchedHoster$INTERNAL_DATA_SEPARATOR$language",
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
        val parts = hoster.internalData.split(INTERNAL_DATA_SEPARATOR, limit = 2)
        val matchedHoster = parts[0]
        val language = parts.getOrElse(1) { "?" }

        val url = getRedirectedUrl(hoster.hosterUrl)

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

    // /r?t=<token> redirects to the real hoster; tokens look per-request, so skip the cache
    private suspend fun getRedirectedUrl(url: String): String {
        val finalUrl = client.get(url, headers, CacheControl.FORCE_NETWORK).use {
            it.request.url
        }
        if (finalUrl.host == baseUrl.toHttpUrl().host) {
            throw Exception("Redirect did not leave the site (captcha gate or link page?)")
        }
        return finalUrl.toString()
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

        private val INVISIBLE_CHARS_REGEX = Regex("[\\u200B-\\u200D\\uFEFF]")
        private val SERIES_PATH_REGEX = Regex("""/anime/[^/?#]+""")
        private val ONCLICK_URL_REGEX = Regex("""window\.location='([^']+)'""")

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
