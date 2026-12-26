package eu.kanade.tachiyomi.animeextension.pl.ogladajanime

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class OgladajAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val apiHeaders = Headers.Builder()
        .set("Accept", "application/json, text/plain, */*")
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("Accept-Language", "pl,en-US;q=0.7,en;q=0.3")
        .set("Host", baseUrl.toHttpUrl().host)
        .build()

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request {
        val body = FormBody.Builder()
            .add("page", "$page")
            .add("search_type", "page")
            .build()
        return POST("$baseUrl/manager.php?action=get_search", apiHeaders, body)
    }

    private fun popularParse(response: Response): AnimesPage {
        val animeParse = response.parseAs<FetchAnime>()

        val cleanHtml = animeParse.data.replace(Regex("[\\t\\n\\r]+"), "")
        var counter = 0
        val document = Jsoup.parse(cleanHtml).select("div.anime-item div.card.bg-white").map { element ->
            counter++
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
                thumbnail_url = element.selectFirst("img")?.attr("data-srcset")
                title = element.selectFirst("h5.card-title > a")!!.text()
            }
        }
        val hasNextPage = counter >= 25

        return AnimesPage(document, hasNextPage)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int): Request {
        val body = FormBody.Builder()
            .add("page", "$page")
            .add("search_type", "new")
            .build()
        return POST("$baseUrl/manager.php?action=get_search", apiHeaders, body)
    }

    private fun latestParse(response: Response): AnimesPage = popularParse(response)

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val body = FormBody.Builder()
            .add("page", "$page")
            .add("search_type", "name")
            .add("search", query)
            .build()
        return POST("$baseUrl/manager.php?action=get_search", apiHeaders, body)
    }

    private fun searchParse(response: Response): AnimesPage = popularParse(response)

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedAnime = detailsParse(response.useAsJsoup()).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(episodesRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        status = parseStatus(document.select("div.col-12 > p.m-0:contains(Status)").text())
        description = document.selectFirst("p#animeDesc")?.text()
        genre = document.select("div.row > div.col-12 > span.badge[href^=/search/name/]").joinToString(", ") {
            it.text()
        }
        author = document.select("div.row > div.col-12:contains(Studio:) > span.badge[href=#]").joinToString(", ") {
            it.text()
        }
    }

    // ============================== Episodes ==============================
    private fun episodesRequest(anime: SAnime): Request {
        val url = baseUrl + anime.url
        return GET(url, apiHeaders)
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        return document.select(episodeListSelector()).map(::episodeFromElement).reversed()
    }

    private fun episodeListSelector() = "ul#ep_list > li:has(div > img)"

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        val episodeNumber = element.attr("value").toFloatOrNull() ?: 0f
        val episodeText = element.select("div > div > p").text()

        val episodeImg = element.select("div > img").attr("alt").uppercase()

        if (episodeText.isNotEmpty()) {
            episode.name = if (episodeImg == "PL") {
                "${episodeNumber.toInt()} $episodeText"
            } else {
                "${episodeNumber.toInt()} [$episodeImg] $episodeText"
            }
        } else {
            episode.name = if (episodeImg == "PL") {
                "${episodeNumber.toInt()} Odcinek"
            } else {
                "${episodeNumber.toInt()} [$episodeImg] Odcinek"
            }
        }

        episode.episode_number = episodeNumber
        episode.url = element.attr("ep_id")

        return episode
    }

    // ============================ Video Links ==============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoRequest(episode: SEpisode): Request = GET("$baseUrl:8443/Player/${episode.url}", apiHeaders)

    private fun videoParse(response: Response): List<Video> {
        val players = response.parseAs<List<ApiPlayer>>()

        return players.map { player ->
            val host = Regex("""https?://(?:www\.)?([^/]+)""")
                .find(player.mainUrl)
                ?.groupValues
                ?.get(1)
                ?: "unknown-host"
            Video(
                url = player.mainUrl,
                quality = if (player.extra == "inv") "[Odwrócone Kolory] $host - ${player.res}p" else "$host - ${player.res}p",
                videoUrl = player.src,
                headers = null,
            )
        }
    }

    // ============================= Utilities ==============================

    @Serializable
    data class ApiPlayer(
        val mainUrl: String,
        val label: String,
        val res: Int,
        val src: String,
        val type: String,
        val extra: String,
        val startTime: Int,
        val endTime: Int,
        val ageValidation: Boolean,
        val youtube: String? = null,
    )

    @Serializable
    data class FetchAnime(
        val title: String,
        val data: String,
        val gen_time: Int,
    )

    private fun parseStatus(statusString: String): Int = when {
        statusString.lowercase().contains("emitowane") -> SAnime.ONGOING
        statusString.lowercase().contains("zakończone") -> SAnime.COMPLETED
        statusString.lowercase().contains("zapowiedź") -> SAnime.ON_HIATUS
        statusString.lowercase().contains("deklaracja") -> SAnime.ON_HIATUS
        else -> SAnime.UNKNOWN
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "1080")!!
        return this.sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferowana jakość"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }
}
