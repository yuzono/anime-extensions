package eu.kanade.tachiyomi.animeextension.it.animesaturn

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar
import kotlin.io.encoding.Base64

@Source
abstract class AnimeSaturn :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/ongoing/$page")

    private fun popularAnimeSelector(): String = "a.group[href]:not(.flex)"

    private fun formatTitle(titlestring: String): String = titlestring.replace("(ITA)", "Dub ITA")

    private fun popularAnimeFromElement(element: Element): SAnime = searchAnimeFromElement(element)

    private fun popularAnimeNextPageSelector(): String = "a[rel=\"next\"]"

    private fun Document.toAnimesPage(selector: String, nextPageSelector: String?, from: (Element) -> SAnime): AnimesPage = AnimesPage(select(selector).map(from), nextPageSelector?.let { selectFirst(it) } != null)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int): Request = GET("$baseUrl/newest/$page")

    private fun latestUpdatesSelector(): String = "a.group[href]:not(.flex)"

    private fun latestUpdatesFromElement(element: Element): SAnime = searchAnimeFromElement(element)

    private fun latestUpdatesNextPageSelector(): String = "a[rel=\"next\"]"

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val parameters = getSearchParameters(filters)
        return GET("$baseUrl/filter/$page?key=$query$parameters")
    }

    private fun searchAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        anime.title = formatTitle(element.selectFirst("h3")!!.text())
        anime.thumbnail_url = element.selectFirst("img")?.attr("src")
        return anime
    }

    private fun searchAnimeNextPageSelector(): String = "a[rel=\"next\"]"

    private fun searchAnimeSelector(): String = "a.group[href]:not(.flex)"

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
            client.newCall(episodeRequest(anime)).awaitSuccess().use { response ->
                response.asJsoup().select(episodeListSelector()).map(::episodeFromElement).reversed()
            }
        } else {
            episodes
        },
    )

    private fun detailsRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.title = formatTitle(document.selectFirst("h1")!!.text())
        anime.author = document.selectFirst("div a[href*=studios]")?.text()
        anime.status = parseStatus(document.selectFirst("div a[href*=states]")?.text().orEmpty())
        anime.genre = document.select("div a[href*=categories]").joinToString { it.text() }
        anime.thumbnail_url = document.selectFirst("img[src*=locandine]")?.attr("src")
        val alterTitle = formatTitle(
            document.selectFirst("p.mt-1")?.text().orEmpty(),
        ).replace("(ITA)", "").trim()
        anime.description = document.selectFirst("section:has(h2) div")?.text()?.trim().orEmpty()
        if (!anime.title.contains(alterTitle, true) && !alterTitle.isEmpty()) anime.description = anime.description + "\n\nTitolo Alternativo: " + alterTitle
        return anime
    }

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("In corso") -> SAnime.ONGOING
        statusString.contains("Finito") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun episodeRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    private fun episodeListSelector() = "a.ep-tile"

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(element.attr("href").replace("episode/", "anime/").replace("watch/", "stream/"))
        val epText = element.attr("title")
        episode.episode_number = epText.substringAfter("Episodio ").toFloatOrNull() ?: 0f
        episode.name = epText
        return episode
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoRequest(episode: SEpisode): Request {
        val episodePage = client.newCall(GET(baseUrl + episode.url)).execute().asJsoup()
        val url = episodePage.selectFirst("iframe")!!.attr("src")
        return Request.Builder()
            .url(url.replace("?", "/playlist?"))
            .header("Referer", url)
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private fun videoParse(response: Response): List<Video> {
        if (response.code != 200) {
            return emptyList()
        }

        val token = response.request.url.queryParameter("token") ?: return emptyList()
        val playlistModel = response.parseAs<PlaylistModel>()
        val videoUrl = decodeUrl(playlistModel.d, token)
        if (videoUrl.contains(".mp4")) {
            return listOf(
                Video(
                    videoUrl = videoUrl,
                    videoTitle = "Qualità predefinita",
                ),
            )
        }

        return playlistUtils.extractFromHls(videoUrl)
    }

    private fun decodeUrl(url: String, token: String): String {
        val base = Base64.decode(url).decodeToString()
        val builder = StringBuilder()
        for (i in base.indices) {
            builder.append(base[i].code.xor(token[i % token.length].code).toChar())
        }
        return builder.toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prQuality = preferences.getString(PREF_QUALITY, QUALITY_DEFAULT)!!

        return sortedWith(
            compareByDescending { it.videoTitle.contains(prQuality) },
        )
    }

    // ============================== Filters ===============================

    internal class Genre(val id: String) : AnimeFilter.CheckBox(id)
    private class GenreList(genres: List<Genre>) : AnimeFilter.Group<Genre>("Generi", genres)
    private fun getGenres() = listOf(
        Genre("Arti Marziali"),
        Genre("Avventura"),
        Genre("Azione"),
        Genre("Bambini"),
        Genre("Commedia"),
        Genre("Demenziale"),
        Genre("Demoni"),
        Genre("Drammatico"),
        Genre("Ecchi"),
        Genre("Fantasy"),
        Genre("Gioco"),
        Genre("Harem"),
        Genre("Hentai"),
        Genre("Horror"),
        Genre("Isekai"),
        Genre("Josei"),
        Genre("Magia"),
        Genre("Mecha"),
        Genre("Militari"),
        Genre("Mistero"),
        Genre("Musicale"),
        Genre("Parodia"),
        Genre("Polizia"),
        Genre("Psicologico"),
        Genre("Romantico"),
        Genre("Samurai"),
        Genre("Sci-Fi"),
        Genre("Scolastico"),
        Genre("Seinen"),
        Genre("Sentimentale"),
        Genre("Shoujo Ai"),
        Genre("Shoujo"),
        Genre("Shounen Ai"),
        Genre("Shounen"),
        Genre("Slice of Life"),
        Genre("Soprannaturale"),
        Genre("Spazio"),
        Genre("Sport"),
        Genre("Storico"),
        Genre("Superpoteri"),
        Genre("Thriller"),
        Genre("Vampiri"),
        Genre("Veicoli"),
        Genre("Yaoi"),
        Genre("Yuri"),
    )

    internal class Year(val id: String) : AnimeFilter.CheckBox(id)
    private class YearList(years: List<Year>) : AnimeFilter.Group<Year>("Anno di Uscita", years)
    private fun getYears(): List<Year> {
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        return (1967..currentYear).map { Year(it.toString()) }
    }

    internal class State(val id: String, name: String) : AnimeFilter.CheckBox(name)
    private class StateList(states: List<State>) : AnimeFilter.Group<State>("Stato", states)
    private fun getStates() = listOf(
        State("0", "In corso"),
        State("1", "Finito"),
        State("2", "Non rilasciato"),
        State("3", "Droppato"),
    )

    internal class Lang(val id: String, name: String) : AnimeFilter.CheckBox(name)
    private class LangList(langs: List<Lang>) : AnimeFilter.Group<Lang>("Lingua", langs)
    private fun getLangs() = listOf(
        Lang("jp", "Subbato"),
        Lang("it", "Doppiato"),
    )

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenreList(getGenres()),
        YearList(getYears()),
        StateList(getStates()),
        LangList(getLangs()),
    )

    private fun getSearchParameters(filters: AnimeFilterList): String {
        var totalstring = ""
        var variantgenre = 0
        var variantstate = 0
        var variantyear = 0
        filters.forEach { filter ->
            when (filter) {
                is GenreList -> { // ---Genre
                    filter.state.forEach { genre ->
                        if (genre.state) {
                            totalstring = totalstring + "&categories%5B" + variantgenre.toString() + "%5D=" + genre.id
                            variantgenre++
                        }
                    }
                }

                is YearList -> { // ---Year
                    filter.state.forEach { year ->
                        if (year.state) {
                            totalstring = totalstring + "&years%5B" + variantyear.toString() + "%5D=" + year.id
                            variantyear++
                        }
                    }
                }

                is StateList -> { // ---State
                    filter.state.forEach { state ->
                        if (state.state) {
                            totalstring = totalstring + "&states%5B" + variantstate.toString() + "%5D=" + state.id
                            variantstate++
                        }
                    }
                }

                is LangList -> { // ---Lang
                    filter.state.forEach { lang ->
                        if (lang.state) {
                            totalstring = totalstring + "&languages%5B0%5D=" + lang.id
                        }
                    }
                }

                else -> {}
            }
        }
        return totalstring
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY,
            title = "Qualità preferita",
            entries = QUALITY_ENTRIES,
            entryValues = QUALITY_VALUES,
            default = QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val PREF_QUALITY = "preferred_quality"
        private val QUALITY_VALUES = listOf("1080", "720", "480", "360", "240", "144")
        private val QUALITY_ENTRIES = QUALITY_VALUES.map { "${it}p" }
        private val QUALITY_DEFAULT = QUALITY_VALUES.first()
    }

    @Serializable
    data class PlaylistModel(val d: String, val p: String, val t: String)
}
