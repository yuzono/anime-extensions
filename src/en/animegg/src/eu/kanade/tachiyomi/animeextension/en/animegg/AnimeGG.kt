package eu.kanade.tachiyomi.animeextension.en.animegg

import android.annotation.SuppressLint
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class AnimeGG :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[SUBBED]"
        private val LANGUAGE_LIST = listOf("[SUBBED]", "[DUBBED]", "[RAW]")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = listOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "AnimeGG"
        private val SERVER_LIST = listOf("AnimeGG")

        private val jsonRegexFix by lazy { Regex("""(?<=[{,])\s*['"]?(\w+)['"]?\s*:""") }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/popular-series?sortBy=hits&sortDirection=DESC&ongoing&limit=50&start=0")
        .useAsJsoup()
        .toPopularAnimesPage()

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/popular-series?sortBy=createdAt&sortDirection=DESC&ongoing&limit=50&start=0")
        .useAsJsoup()
        .toPopularAnimesPage()

    private fun Document.toPopularAnimesPage(): AnimesPage {
        val animeList = select(".fea").mapNotNull { element ->
            SAnime.create().apply {
                title = element.selectFirst(".rightpop a")?.text() ?: return@mapNotNull null
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
                setUrlWithoutDomain(element.select(".rightpop a").attr("abs:href"))
            }
        }
        return AnimesPage(animeList, false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        if (query.isBlank() && genreFilter.state == 0) return getPopularAnime(page)

        val url = if (query.isNotBlank()) {
            "$baseUrl/search/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .build()
        } else {
            "$baseUrl/${genreFilter.toUriPart()}/page/$page".toHttpUrl()
        }
        val document = client.get(url).useAsJsoup()
        val animeList = document.select(".mse").mapNotNull { element ->
            SAnime.create().apply {
                title = element.selectFirst(".first h2")?.text() ?: return@mapNotNull null
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
                setUrlWithoutDomain(element.attr("abs:href"))
            }
        }
        return AnimesPage(animeList, false)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get("$baseUrl${anime.url}").useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) parseAnimeDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodeList(document) else episodes,
        )
    }

    private fun parseAnimeDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst(".media-body h1")?.text() ?: anime.title
        status = if (document.location().contains("/series/")) SAnime.UNKNOWN else SAnime.COMPLETED
        description = document.selectFirst(".ptext")?.text()
        genre = document.select(".tagscat a").joinToString { it.text() }
        thumbnail_url = document.selectFirst(".media .media-object")?.attr("abs:src")
        document.select(".infoami span").map { it.text() }
            .firstOrNull { "Status" in it }
            ?.let { status = parseStatus(it) }
    }

    private fun parseStatus(span: String): Int {
        val status = span.substringAfter("Status:").trim()
        return when {
            "Completed" in status -> SAnime.COMPLETED
            "Ongoing" in status -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private fun parseEpisodeList(document: Document): List<SEpisode> = document.select(".newmanga li div").mapIndexed { idx, episode ->
        val episodeNumber = episode.selectFirst(".anm_det_pop strong")?.getEpNumber() ?: (idx + 1F)
        val title = episode.select(".anititle").text()
        SEpisode.create().apply {
            episode_number = episodeNumber
            name = when {
                episodeNumber.formatEp() in title -> episode.select(".anititle").text()
                else -> "Episode ${episodeNumber.formatEp()} - ${episode.select(".anititle").text()}"
            }
            scanlator = episode.select(".btn-xs").joinToString { it.text() }
            setUrlWithoutDomain(episode.select(".anm_det_pop").attr("abs:href"))
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get("$baseUrl${episode.url}").useAsJsoup()
        return document.select("iframe").mapNotNull {
            val link = it.attr("abs:src").takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val mode = when (it.closest(".tab-pane")?.attr("id")) {
                "subbed-Animegg" -> "[SUBBED]"
                "dubbed-Animegg" -> "[DUBBED]"
                "raw-Animegg" -> "[RAW]"
                else -> ""
            }
            Hoster(
                hosterUrl = link,
                hosterName = "$mode AnimeGG".trim(),
                internalData = mode,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val link = hoster.hosterUrl
        val mode = hoster.internalData
        val embedPlayer = client.get(link).useAsJsoup()
        val scriptData = embedPlayer.selectFirst("script:containsData(var videoSources =)")?.data() ?: return emptyList()
        val host = link.toHttpUrlOrNull()?.host ?: ""
        val videoHeaders = headers.newBuilder().add("referer", "https://$host").build()
        val jsonString = fixJsonString(scriptData.substringAfter("var videoSources = ").substringBefore(";"))
        return jsonString.parseAs<Array<GgVideo>>().map { video ->
            val videoUrl = if (video.file.startsWith("http")) video.file else "https://$host${video.file}"
            Video(videoUrl = videoUrl, videoTitle = "$mode AnimeGG:${video.label}", headers = videoHeaders)
        }
    }

    private fun fixJsonString(jsonString: String): String = jsonString
        .replace(jsonRegexFix) { mr -> " \"${mr.groupValues[1]}\":" }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains(lang) }
                .thenByDescending { it.hosterName.contains(server, true) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Genre",
            arrayOf(
                Pair("<Seleccionar>", ""),
                Pair("Películas", "peliculas"),
                Pair("Series", "series"),
            ),
        )

    private fun Element?.getEpNumber(): Float? {
        val input = this?.text() ?: return null
        val regex = Regex("""(\d+(\.\d+)?)(?:-\d+(\.\d+)?)?$""")
        val matchResult = regex.find(input)
        return matchResult?.groupValues?.get(1)?.toFloatOrNull()
    }

    @SuppressLint("DefaultLocale")
    private fun Float.formatEp(): String = if (this % 1 == 0.0f) {
        String.format(Locale.US, "%.0f", this)
    } else {
        String.format(Locale.US, "%.1f", this)
    }

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    @Serializable
    data class GgVideo(
        val file: String,
        val label: String,
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            title = "Preferred language",
            entries = LANGUAGE_LIST,
            entryValues = LANGUAGE_LIST,
            default = PREF_LANGUAGE_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }
}
