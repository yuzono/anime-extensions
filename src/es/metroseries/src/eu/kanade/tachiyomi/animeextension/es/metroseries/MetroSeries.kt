package eu.kanade.tachiyomi.animeextension.es.metroseries

import androidx.preference.PreferenceScreen
import aniyomi.lib.fastreamextractor.FastreamExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class MetroSeries :
    AniSource(),
    ConfigurableAnimeSource {

    // The site only sorts by date, which is the popular listing
    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = animesPage(listingUrl("cartelera-series", page))

    private suspend fun animesPage(url: HttpUrl): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val hasNextPage = document.selectFirst(".nav-links .current ~ a") != null
        return AnimesPage(document.animeList(), hasNextPage)
    }

    private fun Document.animeList(): List<SAnime> = select("article.movies").map { element ->
        SAnime.create().apply {
            setUrlWithoutDomain(element.selectFirst("a.lnk-blk")!!.absUrl("href"))
            title = element.selectFirst(".entry-title")!!.text()
            thumbnail_url = element.selectFirst(".post-thumbnail img")?.imageUrl()
        }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val text = query.trim()
        if (text.isNotEmpty()) return animesPage(listingUrl("", page) { addQueryParameter("s", text) })

        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected ?: Type.SERIES
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.selected.orEmpty()
        if (genre.isEmpty()) return animesPage(listingUrl(type.path, page))
        return animesPage(listingUrl("category/$genre", page) { addQueryParameter("type", type.value) })
    }

    override fun getFilterList(): AnimeFilterList = getFilters()

    private fun listingUrl(path: String, page: Int, block: HttpUrl.Builder.() -> Unit = {}): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        if (path.isNotEmpty()) addPathSegments(path)
        if (page > 1) addPathSegments("page/$page")
        addPathSegment("")
        block()
    }.build()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        // A movie is its own single episode
        val isMovie = getAnimeUrl(anime).toHttpUrl().pathSegments.first() == "pelicula"
        if (!fetchDetails && (!fetchEpisodes || isMovie)) {
            return SAnimeUpdate(anime, if (fetchEpisodes) movieEpisode(anime) else episodes)
        }

        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime, isMovie) else anime,
            episodes = when {
                !fetchEpisodes -> episodes
                isMovie -> movieEpisode(anime)
                else -> fetchEpisodeList(document)
            },
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime, isMovie: Boolean) = SAnime.create().apply {
        val info = document.selectFirst("article.single")!!
        url = anime.url
        title = info.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = info.selectFirst(".post-thumbnail img")?.imageUrl() ?: anime.thumbnail_url
        genre = info.select(".genres a").joinToString { it.text() }.takeIf(String::isNotEmpty)
        status = if (isMovie) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildList {
            val synopsis = info.select(".description p")
                .map { it.text() }
                .filter(String::isNotEmpty)
                .joinToString("\n\n")
            // A few synopses aren't in paragraphs
            add(synopsis.ifEmpty { info.select(".description").text() })
            info.selectFirst(".entry-meta .year")?.let { add("Año: ${it.text()}") }
            // Unrated titles have a 0
            info.selectFirst(".vote .num")?.text()
                ?.takeIf { (it.toFloatOrNull() ?: 0f) > 0f }
                ?.let { add("TMDB: $it") }
        }.filter(String::isNotEmpty).joinToString("\n\n").takeIf(String::isNotEmpty)
    }

    // Lazy images have a placeholder in `src`
    private fun Element.imageUrl(): String? = absUrl(if (hasAttr("data-src")) "data-src" else "src")
        .takeIf(String::isNotEmpty)
        ?.replace(TMDB_SIZE_REGEX, "/w500/")

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(getAnimeUrl(anime)).useAsJsoup().animeList()
        return if (animes.isEmpty()) emptyList() else listOf(Related("Recomendadas", animes))
    }

    // ============================== Episodes ==============================

    private fun movieEpisode(anime: SAnime) = listOf(
        SEpisode.create().apply {
            url = anime.url
            name = "Película"
            episode_number = 1f
        },
    )

    // The page itself only has the first season, cut at 100 episodes.
    // A season that fails to load fails the whole list: skipping it would remove its episodes from the library.
    private suspend fun fetchEpisodeList(document: Document): List<SEpisode> = document.select(".sel-temp a[data-season]")
        .sortedBy { it.attr("data-season").toIntOrNull() ?: 0 }
        .parallelMap { fetchSeason(it.attr("data-post"), it.attr("data-season")) }
        .flatten()
        // Counted across the seasons
        .onEachIndexed { index, episode -> episode.episode_number = (index + 1).toFloat() }
        .reversed()

    private suspend fun fetchSeason(post: String, season: String): List<SEpisode> {
        val body = FormBody.Builder()
            .add("action", "action_select_season")
            .add("season", season)
            .add("post", post)
            .build()
        return client.post("$baseUrl/wp-admin/admin-ajax.php", body).useAsJsoup()
            .select("article.episodes")
            .mapIndexed { index, element ->
                // "1x5"
                val number = element.selectFirst(".num-epi")?.text()?.substringAfter('x', "")
                SEpisode.create().apply {
                    setUrlWithoutDomain(element.selectFirst("a.lnk-blk")!!.absUrl("href"))
                    name = "T$season - Episodio ${number.orEmpty().ifEmpty { "${index + 1}" }}"
                }
            }
    }

    // ============================ Video Links =============================

    // One option per language; the player each one embeds is only looked up when it's loaded
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).useAsJsoup()
        return document.select(".aa-tbs-video a[href^=#]").mapNotNull { option ->
            val embedUrl = document.getElementById(option.attr("href").removePrefix("#"))
                ?.selectFirst("iframe[data-src]")
                ?.absUrl("data-src")
                ?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            // "-Latino", or "Fastream -Latino"
            val language = option.selectFirst(".server")?.text().orEmpty().substringAfterLast('-').trim()
            Hoster(hosterUrl = embedUrl, hosterName = language.ifEmpty { option.text() })
        }
    }

    private val fastreamExtractor by lazy { FastreamExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val playerUrl = client.get(hoster.hosterUrl).useAsJsoup().selectFirst("iframe[src]")?.absUrl("src")
        // Every player of the site is on Fastream
        if (playerUrl?.toHttpUrlOrNull()?.host != FASTREAM_HOST) return emptyList()
        // The extractor makes blocking calls
        return withContext(Dispatchers.IO) {
            fastreamExtractor.videosFromUrl(playerUrl, prefix = "Fastream - ", needsSleep = false)
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = Language.fromPreference(preferences.getString(PREF_LANGUAGE_KEY, null))
        return sortedByDescending { it.hosterName.equals(language.siteName, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!.toInt()
        return sortedWith(
            compareByDescending<Video> { it.quality() == quality }.thenByDescending { it.quality() },
        )
    }

    private fun Video.quality(): Int = QUALITY_REGEX.find(videoTitle)?.groupValues?.get(1)?.toInt() ?: 0

    private enum class Language(val label: String, val siteName: String, val preference: String) {
        LATINO("Latino", "Latino", "[LAT]"),
        CASTELLANO("Castellano", "Castellano", "[CAST]"),
        SUBTITLED("Subtitulado", "VOSE", "[SUB]"),
        ;

        companion object {
            fun fromPreference(value: String?): Language = entries.firstOrNull { it.preference == value } ?: LATINO
        }
    }

    // ============================= Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = Language.LATINO.preference,
            title = "Idioma preferido",
            summary = "%s",
            entries = Language.entries.map { it.label },
            entryValues = Language.entries.map { it.preference },
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val FASTREAM_HOST = "fastream.to"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val TMDB_SIZE_REGEX = Regex("""/w\d+/""")

        private const val PREF_LANGUAGE_KEY = "preferred_language"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")
    }
}
