package eu.kanade.tachiyomi.animeextension.de.filmpalast

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors.EvoloadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class FilmPalast :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/movies/top/page/$page")

    private fun popularAnimeSelector(): String = "article.liste > a"

    private fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        val file = element.select("img").attr("src")
        anime.thumbnail_url = "$baseUrl$file"
        anime.title = element.attr("title")
        return anime
    }

    private fun popularAnimeNextPageSelector(): String = "a.pageing:contains(vorwärts)"

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, from: (Element) -> SAnime): AnimesPage = AnimesPage(select(selector).map(from), nextPageSelector?.let { selectFirst(it) } != null)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int): Request = GET("$baseUrl/page/$page")

    private fun latestUpdatesSelector(): String = "article.liste > a"

    private fun latestUpdatesFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        val file = element.select("img").attr("src")
        anime.thumbnail_url = "$baseUrl$file"
        anime.title = element.attr("title")
        return anime
    }

    private fun latestUpdatesNextPageSelector(): String = "a.pageing:contains(vorwärts)"

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = "$baseUrl/search/title/$query/$page"
        return GET(url)
    }

    private fun searchAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        val file = element.select("img").attr("src")
        anime.thumbnail_url = "$baseUrl$file"
        anime.title = element.attr("title")
        return anime
    }

    private fun searchAnimeNextPageSelector(): String = "a.pageing:contains(vorwärts)"

    private fun searchAnimeSelector(): String = "article.liste > a"

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { detailsParse(it.asJsoup()) }.apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        },
    )

    private fun detailsRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val file = document.select("img.cover2").attr("src")
        anime.thumbnail_url = "$baseUrl$file"
        anime.title = document.select("h2.bgDark").text()
        anime.genre = document.select("#detail-content-list > li:nth-child(2) > span").joinToString(", ") { it.text() }
        anime.description = document.select("#detail-content-list > li:nth-child(3) > span").text()
        anime.author = document.select("#detail-content-list > li:nth-child(4) > span").joinToString(", ") { it.text() }
        anime.status = SAnime.COMPLETED
        return anime
    }

    private fun episodeRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        val episode = SEpisode.create()
        episode.name = "Film"
        episode.episode_number = 1F
        episode.setUrlWithoutDomain(document.select("link[rel=canonical]").attr("href"))
        episodeList.add(episode)
        return episodeList.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videoRequest(episode: SEpisode): Request = GET(getEpisodeUrl(episode), headers)

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return videosFromElement(document)
    }

    private fun videosFromElement(document: Document): List<Video> {
        val elements = document.select("ul.currentStreamLinks > li > a")
        val hosterSelection = preferences.getStringSet(PREF_SELECTION_KEY, PREF_SELECTION_DEFAULT)!!
        return elements.mapNotNull { element ->
            val url = element.attr("abs:href").ifEmpty {
                element.attr("abs:data-player-url")
            }
            when {
                url.contains("voe") && hosterSelection.contains("voe") ->
                    VoeExtractor(client, headers).videosFromUrl(url)

                url.contains("streamtape") && hosterSelection.contains("stape") -> {
                    runCatching {
                        val stapeHeaders = Headers.headersOf(
                            "Referer",
                            baseUrl,
                            "Cookie",
                            "Fuck Streamtape because they add concatenation to fuck up scrapers",
                        )
                        // from lib streamtape-extractor
                        // TODO: add headers param to lib, so we can use the
                        // lib in cases like this.
                        val doc = client.newCall(GET(url, headers = stapeHeaders))
                            .execute()
                            .asJsoup()

                        val targetLine = "document.getElementById('robotlink')"
                        val script = doc.selectFirst("script:containsData($targetLine)")
                            ?.data()
                            ?.substringAfter("$targetLine.innerHTML = '")
                            ?: return@runCatching null
                        val videoUrl = "https:" + script.substringBefore("'") +
                            script.substringAfter("+ ('xcd").substringBefore("'")
                        listOf(Video(videoUrl = videoUrl, videoTitle = "Streamtape"))
                    }.getOrNull()
                }

                url.contains("evoload") && hosterSelection.contains("evo") -> {
                    val quality = "Evoload"
                    document.selectFirst("#EvoVid_html5_api")?.attr("src")?.let { videoUrl ->
                        if (videoUrl.contains("EvoStreams")) {
                            listOf(Video(videoUrl = videoUrl, videoTitle = quality))
                        } else {
                            EvoloadExtractor(client).videoFromUrl(url, quality)
                        }
                    }
                }

                "wolfstream" in url && hosterSelection.contains("wolf") -> {
                    client.newCall(GET(url, headers)).execute()
                        .asJsoup()
                        .selectFirst("script:containsData(sources)")
                        ?.data()
                        ?.let { jsData ->
                            val videoUrl = jsData.substringAfter("{file:\"").substringBefore("\"")
                            listOf(Video(videoUrl = videoUrl, videoTitle = "WolfStream", headers = headers))
                        }
                }

                else -> null
            }
        }.flatten()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val hoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoUrl.contains(hoster) },
        ).reversed()
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val hosterPref = ListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = PREF_HOSTER_TITLE
            entries = PREF_HOSTER_ENTRIES
            entryValues = PREF_HOSTER_VALUES
            setDefaultValue(PREF_HOSTER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        val subSelection = MultiSelectListPreference(screen.context).apply {
            key = PREF_SELECTION_KEY
            title = PREF_SELECTION_TITLE
            entries = PREF_SELECTION_ENTRIES
            entryValues = PREF_SELECTION_VALUES
            setDefaultValue(PREF_SELECTION_DEFAULT)

            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }
        screen.addPreference(hosterPref)
        screen.addPreference(subSelection)
    }

    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_TITLE = "Standard-Hoster"
        private const val PREF_HOSTER_DEFAULT = "https://voe.sx"
        private val PREF_HOSTER_ENTRIES = arrayOf(
            "Voe",
            "Streamtape",
            "Evoload",
            "WolfStream",
        )
        private val PREF_HOSTER_VALUES = arrayOf(
            "https://voe.sx",
            "https://streamtape.com",
            "https://evoload.io",
            "https://wolfstream",
        )

        private const val PREF_SELECTION_KEY = "hoster_selection"
        private const val PREF_SELECTION_TITLE = "Hoster auswählen"
        private val PREF_SELECTION_ENTRIES = PREF_HOSTER_ENTRIES
        private val PREF_SELECTION_VALUES = arrayOf(
            "voe",
            "stape",
            "evo",
            "wolf",
        )
        private val PREF_SELECTION_DEFAULT = PREF_SELECTION_VALUES.toSet()
    }
}
