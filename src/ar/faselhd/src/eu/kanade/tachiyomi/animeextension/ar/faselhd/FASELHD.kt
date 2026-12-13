package eu.kanade.tachiyomi.animeextension.ar.faselhd

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.synchrony.Deobfuscator
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.CustomUrlPreferences
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

@Source
abstract class FASELHD :
    AniSource(),
    ConfigurableAnimeSource {

    // Not lazy, so a domain saved by the old setting moves before the generated baseUrl first reads the preferences
    private val preferences = getPreferences {
        CustomUrlPreferences.migrate(this, "custom_domain", "https://www.faselhds.biz")
    }

    override val supportsLatest = true

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // Covers and other app-made requests
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // headers is built once, so set the Referer again for a custom URL changed since
    private val docHeaders: Headers
        get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/anime/page/$page", docHeaders).use { it.asJsoup().toAnimesPage() }

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select(ANIME_SELECTOR).mapNotNull(::animeFromElement)
        val hasNextPage = selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element): SAnime? {
        val img = element.selectFirst("div.imgdiv-class img") ?: element.selectFirst("img")
        val animeTitle = img?.attr("alt")?.takeIf { it.isNotEmpty() } ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(element.absUrl("href"))
            title = animeTitle
            thumbnail_url = img.attr("data-src")
        }
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/most_recent/page/$page", docHeaders).use { it.asJsoup().toAnimesPage() }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val sectionFilter = filterList.firstInstance<SectionFilter>()
        val categoryFilter = filterList.firstInstance<CategoryFilter>()
        val genreFilter = filterList.firstInstance<GenreFilter>()
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) {
                addPathSegment("page")
                addPathSegment("$page")
                addQueryParameter("s", query)
            } else {
                if (sectionFilter.state != 0) {
                    addPathSegment(sectionFilter.toUriPart())
                } else if (categoryFilter.state != 0) {
                    addPathSegment(categoryFilter.toUriPart())
                    addPathSegment(genreFilter.toUriPart().lowercase())
                } else {
                    throw Exception("من فضلك اختر قسم او نوع")
                }
                addPathSegment("page")
                addPathSegment("$page")
            }
        }.build()
        return client.get(url, docHeaders).use { it.asJsoup().toAnimesPage() }
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                animeDetailsParse(document).apply {
                    url = anime.url
                    if (title.isEmpty()) title = anime.title
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.title = document.select("meta[itemprop=name]").attr("content")
        anime.genre = document.select("span:contains(تصنيف) > a, span:contains(مستوى) > a").joinToString { it.text() }

        val cover = document.select("div.posterImg img.poster").attr("src")
        anime.thumbnail_url = cover.ifEmpty {
            document.select("div.col-xl-2 > div.seasonDiv:nth-child(1) > img").attr("data-src")
        }
        anime.description = document.select("div.singleDesc").text()
        anime.status = parseStatus(document.select("span:contains(حالة)").text().replace("حالة ", "").replace("المسلسل : ", ""))
        anime.initialized = true
        return anime
    }

    private fun parseStatus(statusString: String): Int = when (statusString) {
        "مستمر" -> SAnime.ONGOING
        else -> SAnime.COMPLETED
    }

    // ============================== Episodes ==============================
    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        val seasons = document.select("$SEASON_LIST_SELECTOR div.col-xl-2")
        if (seasons.isEmpty()) {
            val elements = document.select(EPISODE_SELECTOR)
            // A movie has neither episodes nor seasons, only its short link
            if (elements.isEmpty()) {
                return document.select("div.shortLink").map { element ->
                    SEpisode.create().apply {
                        setUrlWithoutDomain(element.select("span#liskSh").text())
                        name = "مشاهدة"
                    }
                }
            }
            return elements.map(::episodeFromElement).reversed()
        }
        val episodes = mutableListOf<SEpisode>()
        for (season in seasons) {
            val seasonDocument = if (season.selectFirst("div.seasonDiv.active") != null) {
                document
            } else {
                // window.location.href = '<season url>', absolute or relative ('/?p=<id>' on older pages)
                val seasonUrl = quotedRegex.find(season.select("div.seasonDiv").attr("onclick"))?.groupValues?.get(1)
                    ?.let { "$baseUrl/".toHttpUrl().resolve(it) } ?: continue
                getSeasonDocument(seasonUrl)
            }
            // A season with no episodes yet adds nothing
            seasonDocument.select(EPISODE_SELECTOR).mapTo(episodes, ::episodeFromElement)
        }
        return episodes.reversed().distinctBy { it.url }
    }

    // The site answers a burst of requests with 429 for a while, so wait and retry rather than fail the whole episode list
    private suspend fun getSeasonDocument(url: HttpUrl): Document {
        repeat(SEASON_RETRIES) { attempt ->
            try {
                return client.get(url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
            } catch (e: HttpException) {
                if (e.code != 429) throw e
                delay(3.seconds * (attempt + 1))
            }
        }
        return client.get(url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
    }

    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(element.attr("abs:href"))
        episode.name = element.ownerDocument()!!.select("div.seasonDiv.active > div.title").text() + " : " + element.text()
        episode.episode_number = EPISODE_NUMBER_REGEX.find(element.text())?.value?.toFloatOrNull() ?: -1f
        return episode
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, docHeaders, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return document.select(SERVER_SELECTOR).mapNotNull { element ->
            val url = onClickRegex.find(element.attr("onclick"))?.groupValues?.get(1) ?: return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = element.text())
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val doc = client.get(hoster.hosterUrl, docHeaders).use { it.asJsoup() }
        return withContext(Dispatchers.IO) {
            val script = doc.selectFirst("script:containsData(video), script:containsData(mainPlayer)")?.data()
                ?.let(Deobfuscator::deobfuscateScript) ?: ""
            val playlist = videoRegex.find(script)?.value ?: return@withContext emptyList()
            playlistUtils.extractFromHls(if (playlist.startsWith("//")) "https:$playlist" else playlist)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.quality
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    // ============================ Filters =============================

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("هذا القسم يعمل لو كان البحث فارغ"),
        SectionFilter(),
        AnimeFilter.Separator(),
        AnimeFilter.Header("الفلتره تعمل فقط لو كان اقسام الموقع على 'اختر'"),
        CategoryFilter(),
        GenreFilter(),
    )
    private class SectionFilter :
        PairFilter(
            "اقسام الموقع",
            arrayOf(
                Pair("اختر", "none"),
                Pair("جميع الافلام", "all-movies"),
                Pair("افلام اجنبي", "movies"),
                Pair("افلام مدبلجة", "dubbed-movies"),
                Pair("افلام هندي", "hindi"),
                Pair("افلام اسيوي", "asian-movies"),
                Pair("افلام انمي", "anime-movies"),
                Pair("الافلام الاعلي تصويتا", "movies_top_votes"),
                Pair("الافلام الاعلي مشاهدة", "movies_top_views"),
                Pair("الافلام الاعلي تقييما IMDB", "movies_top_imdb"),
                Pair("جميع المسلسلات", "series"),
                Pair("مسلسلات الأنمي", "anime"),
                Pair("المسلسلات الاعلي تقييما IMDB", "series_top_imdb"),
                Pair("المسلسلات القصيرة", "short_series"),
                Pair("المسلسلات الاسيوية", "asian-series"),
                Pair("المسلسلات الاعلي مشاهدة", "series_top_views"),
                Pair("المسلسلات الاسيوية الاعلي مشاهدة", "asian_top_views"),
                Pair("الانمي الاعلي مشاهدة", "anime_top_views"),
                Pair("البرامج التليفزيونية", "tvshows"),
                Pair("البرامج التليفزيونية الاعلي مشاهدة", "tvshows_top_views"),
            ),
        )
    private class CategoryFilter :
        PairFilter(
            "النوع",
            arrayOf(
                Pair("اختر", "none"),
                Pair("افلام", "movies-cats"),
                Pair("مسلسلات", "series_genres"),
                Pair("انمى", "anime-cats"),
            ),
        )
    private class GenreFilter :
        SingleFilter(
            "التصنيف",
            arrayOf(
                "Action", "Adventure", "Animation", "Western", "Sport", "Short", "Documentary", "Fantasy", "Sci-fi", "Romance", "Comedy", "Family", "Drama", "Thriller", "Crime", "Horror", "Biography",
            ).sortedArray(),
        )

    open class SingleFilter(displayName: String, private val vals: Array<String>) : AnimeFilter.Select<String>(displayName, vals) {
        fun toUriPart() = vals[state]
    }
    open class PairFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    // preferred quality settings
    private var SharedPreferences.quality by preferences.delegate(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "الجودة المفضلة",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val ANIME_SELECTOR = "div#postList div.col-xl-2 a"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination li.active + li a.page-link"
        private const val SEASON_LIST_SELECTOR = "div#seasonList"
        private const val EPISODE_SELECTOR = "div.epAll a"
        private const val SERVER_SELECTOR = "li:contains(سيرفر)"
        private const val SEASON_RETRIES = 2

        private val EPISODE_NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val videoRegex = Regex("""(https?:)?//[^"]+\.m3u8""")
        private val quotedRegex = Regex("""['"]([^'"]+)['"]""")
        private val onClickRegex = Regex("""['"](https?://[^'"]+)['"]""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
