package eu.kanade.tachiyomi.animeextension.ar.tuktukcinema

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.megamaxmultiserver.MegaMaxMultiServer
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
import aniyomi.lib.vidlandextractor.VidLandExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.CustomUrlPreferences
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class Tuktukcinema :
    AniSource(),
    ConfigurableAnimeSource {

    // Not lazy, so a domain saved by the old setting moves before the generated baseUrl first reads the preferences
    private val preferences = getPreferences {
        CustomUrlPreferences.migrate(this, "custom_domain", "https://tuktukcinema.top")
    }

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val intl = Intl(
        language = Locale.getDefault().language,
        baseLanguage = "ar",
        availableLanguages = setOf("ar", "en"),
        classLoader = this::class.java.classLoader!!,
    )

    // ============================== Popular ===============================
    // /main/ has a single page: a next page would be the same entries again
    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(client.get("$baseUrl/main/").useAsJsoup().parseAnimes(), false)

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/recent/page/$page/").useAsJsoup().toAnimesPage()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val document = client.get(searchAnimeUrl(page, query, filters)).useAsJsoup()
        if (query.isBlank()) return document.toAnimesPage()
        // Text search results use their own grid, unlike the filter and listing pages
        return AnimesPage(
            document.select("section.tt-catalog div.tt-work-grid > a").map(::searchResultFromElement),
            document.selectFirst("nav.tt-pages a[rel=next]") != null,
        )
    }

    private fun searchResultFromElement(element: Element): SAnime = SAnime.create().apply {
        title = editTitle(element.selectFirst("bdi")!!.text(), details = true)
        thumbnail_url = element.selectFirst("img")?.getImageUrl()
        setUrlWithoutDomain(element.absUrl("href"))
    }

    private fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String = if (query.isNotBlank()) {
        baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .addQueryParameter("page", page.toString())
            .build()
            .toString()
    } else {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val sectionFilter = filterList.firstInstance<SectionFilter>()
        val genreFilter = filterList.firstInstance<GenreFilter>()
        val advancedSection = filterList.firstInstance<AdvancedSection>()
        val advancedGenre = filterList.firstInstance<AdvancedGenre>()
        val advancedRating = filterList.firstInstance<AdvancedRating>()
        baseUrl.toHttpUrl().newBuilder().apply {
            if (advancedSection.state != 0 || advancedGenre.state != 0 || advancedRating.state != 0) {
                addPathSegments("filtering/")
                if (advancedSection.state != 0) {
                    addQueryParameter("category", advancedSection.toUriPart())
                }
                if (advancedGenre.state != 0) {
                    addQueryParameter("genre", advancedGenre.toUriPart())
                }
                if (advancedRating.state != 0) {
                    addQueryParameter("mpaa", advancedRating.toUriPart())
                }
                addQueryParameter("pagenum", page.toString())
            } else {
                if (sectionFilter.state != 0) {
                    addPathSegments(sectionFilter.toUriPart())
                } else if (genreFilter.state != 0) {
                    addPathSegment("genre")
                    addPathSegment(genreFilter.toUriPart())
                } else {
                    throw Exception(intl["please_choose_filters"])
                }
                addQueryParameter("page", page.toString())
            }
        }.build().toString()
    }

    private fun Document.parseAnimes(): List<SAnime> = select("div.Block--Item, div.Small--Box").map(::animeFromElement)

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        parseAnimes(),
        selectFirst("div.pagination ul.page-numbers li a.next") != null,
    )

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        title = element.select("a").attr("title").let { editTitle(it, details = true) }
        thumbnail_url = element.selectFirst("img")?.getImageUrl()
        setUrlWithoutDomain(element.select("a").attr("abs:href"))
    }

    // =========================== Anime Details ============================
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
        genre = document.select("div.catssection li a")
            .mapNotNull { it.text().takeIf(String::isNotBlank)?.translateGenre()?.trim() }
            .joinToString()
        title = document.select("h1.post-title").text().let(::editTitle)
        author = document.select("ul.RightTaxContent li:contains(دولة) a").text()
        description = document.select("div.story").text().trim()
        status = SAnime.COMPLETED
        thumbnail_url = document.selectFirst("div.left div.image img")?.getImageUrl()
    }

    // ============================== Episodes ==============================
    private suspend fun parseEpisodeList(document: Document): List<SEpisode> {
        val seasonsDOM = document.select("section.allseasonss div.Block--Item, section.SeriesSeasons div.Block--Item")
        if (seasonsDOM.isEmpty()) {
            val episodes = parseSeasonEpisodes(document, document.selectFirst("h1.post-title")?.text().orEmpty())
            if (episodes.isNotEmpty()) return episodes
            return SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                name = "مشاهدة"
            }.let(::listOf)
        }

        val documentUrl = document.location().toHttpUrlOrNull()
        return seasonsDOM.reversed().parallelCatchingFlatMap { season ->
            val seasonText = season.select("h3").text()
            val seasonUrl = season.selectFirst("a")?.absUrl("href")?.toHttpUrlOrNull() ?: return@parallelCatchingFlatMap emptyList()
            val seasonDoc = if (seasonUrl == documentUrl) document else client.get(seasonUrl).useAsJsoup()
            parseSeasonEpisodes(seasonDoc, seasonText)
        }
    }

    // Newest first, as the site lists them
    private fun parseSeasonEpisodes(document: Document, seasonText: String): List<SEpisode> = document.select("section.SeriesEpisodes a.SeriesEpisodeCard").map { episode ->
        val episodeNum = episode.selectFirst("div.SeriesEpisodeNumber strong")?.text()?.toFloatOrNull()
        SEpisode.create().apply {
            setUrlWithoutDomain(episode.absUrl("href"))
            name = if (episodeNum != null) {
                "$seasonText : الحلقة ${episodeNum.toString().removeSuffix(".0")}"
            } else {
                "$seasonText : ${episode.select("h3").text()}"
            }
            episodeNum?.let { episode_number = it }
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get("$baseUrl${episode.url}").useAsJsoup()
        return document.select("ul li.server--item").mapNotNull {
            val encoded = it.attr("data-link").substringBefore("0REL0Y").reversed()
            val url = runCatching { String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
                ?: return@mapNotNull null
            val server = it.text()
            if (!isSupported(url, server)) return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = server)
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = extractVideos(hoster.hosterUrl, hoster.hosterName)

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val megaMax by lazy { MegaMaxMultiServer(client, headers) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidBomExtractor by lazy { VidBomExtractor(client) }
    private val vidLandExtractor by lazy { VidLandExtractor(client) }

    private fun isSupported(url: String, server: String): Boolean = "iframe" in url || SUPPORTED_SERVERS.any { it in server }

    private suspend fun extractVideos(
        url: String,
        server: String,
        customQuality: String? = null,
    ): List<Video> = withContext(Dispatchers.IO) {
        when {
            "iframe" in url -> {
                megaMax.extractUrls(url).parallelCatchingFlatMap {
                    extractVideos(it.url, it.name, it.quality)
                }
            }

            "mixdrop" in server -> {
                mixDropExtractor.videosFromUrl(url, "Ar", customQuality?.let { "$it " } ?: "")
            }

            "dood" in server -> {
                doodExtractor.videosFromUrl(url, customQuality)
            }

            "lulustream" in server -> {
                streamWishExtractor.videosFromUrl(url, server.replaceFirstChar(Char::titlecase))
            }

            "krakenfiles" in server -> {
                val page = client.get(url).useAsJsoup()
                page.select("source").mapNotNull {
                    val videoUrl = it.absUrl("src").ifEmpty { return@mapNotNull null }
                    Video(videoUrl = videoUrl, videoTitle = "Kraken" + customQuality?.let { q -> ": $q" }.orEmpty())
                }
            }

            "earnvids" in server -> {
                vidLandExtractor.videosFromUrl(url)
            }

            "Vidbom" in server || "Vidshare" in server || "Govid" in server -> {
                vidBomExtractor.videosFromUrl(url, headers)
            }

            else -> emptyList()
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.quality
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    private fun editTitle(title: String, details: Boolean = false): String {
        REGEX_MOVIE.find(title)?.let { match ->
            val (movieName, type) = match.destructured
            return if (details) "$movieName ($type)".trim() else movieName.trim()
        }

        REGEX_SERIES.find(title)?.let { match ->
            val (seriesName, epNum) = match.destructured
            return when {
                details -> "$seriesName (ep:$epNum)".trim()
                seriesName.contains("الموسم") -> seriesName.substringBefore("الموسم").trim()
                else -> seriesName.trim()
            }
        }

        return title.trim()
    }
    private val genreTranslations by lazy {
        mapOf(
            "جميع الافلام" to intl["All_Movies"],
            "افلام نتفليكس" to intl["Netflix_Movies"],
            "افلام اجنبي" to intl["Foreign_Movies"],
            "افلام هندي" to intl["Indian_Movies"],
            "افلام اسيوي" to intl["Asian_Movies"],
            "افلام انمي" to intl["Anime_Movies"],
            "افلام تركي" to intl["Turkish_Movies"],
            "افلام مدبلجة" to intl["Dubbed_Movies"],
            "أحدث المسلسلات الأجنبي" to intl["Latest_Foreign_Series"],
            "أحدث المسلسلات التركي" to intl["Latest_Turkish_Series"],
            "أحدث المسلسلات الأسيوي" to intl["Latest_Asian_Series"],
            "مسلسلات نتفليكس" to intl["Netflix_Series"],
            "أحدث الانميات" to intl["Latest_Anime"],
            "أحدث البرامج التلفزيونية" to intl["Latest_TV_Shows"],
            "أحدث المسلسلات الهندي" to intl["Latest_Indian_Series"],

            "اكشن" to intl["Action"],
            "مغامرة" to intl["Adventure"],
            "كرتون" to intl["Animation"],
            "فانتازيا" to intl["Fantasy"],
            "خيال-علمي" to intl["Sci-Fi"],
            "رومانسي" to intl["Romance"],
            "كوميدي" to intl["Comedy"],
            "عائلي" to intl["Family"],
            "دراما" to intl["Drama"],
            "اثارة" to intl["Thriller"],
            "غموض" to intl["Mystery"],
            "جريمة" to intl["Crime"],
            "رعب" to intl["Horror"],
            "وثائقي" to intl["Documentary"],
            "تاريخي" to intl["Historical"],

            "حلقات أجنبي" to intl["Foreign_Episodes"],
            "حلقات الأنميات" to intl["Anime_Episodes"],
            "حلقات أسيوي" to intl["Asian_Episodes"],
            "حلقات تركي" to intl["Turkish_Episodes"],
            "برامج تلفزيونية" to intl["TV_Shows"],
            "حلقات هندي" to intl["Indian_Episodes"],
            "عروض مصارعة" to intl["Wrestling_Shows"],
            "الأفلام" to intl["Movies"],
            "انميات" to intl["Anime"],

            "تصفية الفئة العمرية" to intl["age_rating_filter"],
            "لا يقل عن 14 عام" to intl["above_14"],
            "لا يقل عن 17 عام" to intl["above_17"],
            "غير مناسب للأطفال" to intl["not_children"],
            "TV-+13 بارشاد عائلي لمن هم دون 13 سنه" to intl["tv_13"],
            "مناسب للبالغين فقط" to intl["adult_only"],
            "للأطفال أكبر من 7 سنوات" to intl["above_7"],
            "+13 بارشاد عائلي لمن هم دون 13 سنه" to intl["parent_13"],
            "TV-جميع الاعمار" to intl["tv_all_ages"],
            "مناسب للجميع" to intl["all_ages"],
            "لا يقل عن 13 عام" to intl["above_13"],
            "اقل من 6 سنوات" to intl["under_6"],
        )
    }

    private fun String.translateGenre(): String = genreTranslations[this] ?: this

    // ============================ Filters =============================

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header(intl["filter_note"]),
        SectionFilter(intl),
        AnimeFilter.Separator(),
        GenreFilter(intl),
        AnimeFilter.Separator(),
        AnimeFilter.Header(intl["advanced_search"]),
        AdvancedSection(intl),
        AdvancedGenre(intl),
        AdvancedRating(intl),
    )

    private class SectionFilter(intl: Intl) :
        PairFilter(
            intl["section"],
            arrayOf(
                Pair(intl["choose"], ""),
                Pair(intl["All_Movies"], "category/movies-2/"),
                Pair(intl["Netflix_Movies"], "channel/film-netflix-1/"),
                Pair(intl["Foreign_Movies"], "category/movies-2/افلام-اجنبي/"),
                Pair(intl["Indian_Movies"], "category/movies-2/افلام-هندى/"),
                Pair(intl["Asian_Movies"], "category/movies-2/افلام-اسيوي/"),
                Pair(intl["Anime_Movies"], "category/anime-6/افلام-انمي/"),
                Pair(intl["Turkish_Movies"], "category/movies-2/افلام-تركي/"),
                Pair(intl["Dubbed_Movies"], "category/movies-2/افلام-مدبلجة/"),
                Pair(intl["Latest_Foreign_Series"], "sercat/مسلسلات-اجنبي/"),
                Pair(intl["Latest_Turkish_Series"], "sercat/مسلسلات-تركي/"),
                Pair(intl["Latest_Asian_Series"], "sercat/مسلسلات-أسيوي/"),
                Pair(intl["Netflix_Series"], "channel/series-netflix-2/"),
                Pair(intl["Latest_Anime"], "sercat/قائمة-الانمي/"),
                Pair(intl["Latest_TV_Shows"], "sercat/برامج-تلفزيونية/"),
                Pair(intl["Latest_Indian_Series"], "sercat/مسلسلات-هندي/"),
            ),
        )

    private class GenreFilter(intl: Intl) :
        PairFilter(
            intl["genre"],
            arrayOf(
                Pair(intl["choose"], ""),
                Pair(intl["Action"], "اكشن"),
                Pair(intl["Adventure"], "مغامرة"),
                Pair(intl["Animation"], "كرتون"),
                Pair(intl["Fantasy"], "فانتازيا"),
                Pair(intl["Sci-Fi"], "خيال-علمي"),
                Pair(intl["Romance"], "رومانسي"),
                Pair(intl["Comedy"], "كوميدي"),
                Pair(intl["Family"], "عائلي"),
                Pair(intl["Drama"], "دراما"),
                Pair(intl["Thriller"], "اثارة"),
                Pair(intl["Mystery"], "غموض"),
                Pair(intl["Crime"], "جريمة"),
                Pair(intl["Horror"], "رعب"),
                Pair(intl["Historical"], "تاريخي"),
                Pair(intl["Documentary"], "وثائقي"),
            ),
        )

    private class AdvancedSection(intl: Intl) :
        PairFilter(
            intl["section"],
            arrayOf(
                Pair(intl["all"], ""),
                Pair(intl["Foreign_Episodes"], "221258"),
                Pair(intl["Anime_Episodes"], "221271"),
                Pair(intl["Asian_Episodes"], "225978"),
                Pair(intl["Foreign_Movies"], "3"),
                Pair(intl["Turkish_Episodes"], "221316"),
                Pair(intl["Indian_Movies"], "5"),
                Pair(intl["TV_Shows"], "238759"),
                Pair(intl["Asian_Movies"], "6"),
                Pair(intl["Indian_Episodes"], "283152"),
                Pair(intl["Anime_Movies"], "8"),
                Pair(intl["Turkish_Movies"], "7"),
                Pair(intl["Dubbed_Movies"], "1521566"),
                Pair(intl["Wrestling_Shows"], "1277168"),
                Pair(intl["Movies"], "2"),
                Pair(intl["Anime"], "225979"),
            ),
        )

    private class AdvancedGenre(intl: Intl) :
        PairFilter(
            intl["genre"],
            arrayOf(
                Pair(intl["all"], ""),
                Pair(intl["Drama"], "24"),
                Pair(intl["Comedy"], "180"),
                Pair(intl["Action"], "49"),
                Pair(intl["Crime"], "50"),
                Pair(intl["Romance"], "26"),
                Pair(intl["Thriller"], "51"),
                Pair(intl["Adventure"], "293186"),
                Pair(intl["Anime"], "244998"),
                Pair(intl["Mystery"], "25"),
                Pair(intl["Fantasy"], "308"),
                Pair(intl["Sci-Fi"], "273"),
                Pair(intl["Horror"], "272"),
                Pair(intl["Historical"], "534"),
                Pair(intl["Documentary"], "97467"),
                Pair(intl["Family"], "731"),
            ),
        )

    private class AdvancedRating(intl: Intl) :
        PairFilter(
            intl["age_rating_filter"],
            arrayOf(
                Pair(intl["all"], ""),
                Pair(intl["above_14"], "240378"),
                Pair(intl["above_17"], "240244"),
                Pair(intl["not_children"], "240660"),
                Pair(intl["tv_13"], "294376"),
                Pair(intl["adult_only"], "240192"),
                Pair(intl["above_7"], "241926"),
                Pair(intl["parent_13"], "293269"),
                Pair(intl["tv_all_ages"], "297197"),
                Pair(intl["all_ages"], "240447"),
                Pair(intl["above_13"], "240363"),
                Pair(intl["under_6"], "241023"),
                Pair("PG-13 - Teens 13 or older", "1530745"),
                Pair("N/A", "1530272"),
                Pair("R - 17+ (violence & profanity)", "1529057"),
                Pair("G - All Ages", "1531434"),
            ),
        )

    open class PairFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun Element.getImageUrl(): String? = when {
        hasAttr("data-src") -> attr("abs:data-src")
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
        else -> attr("abs:src")
    }
        .substringBefore("?")
        .takeIf(String::isNotBlank)

    // =============================== Settings ===============================
    private var SharedPreferences.quality by preferences.delegate(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = intl["preferred_quality"],
            entries = listOf("1080p", "720p", "480p", "360p", "240p"),
            entryValues = listOf("1080", "720", "480", "360", "240"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val REGEX_MOVIE = Regex("""(?:فيلم|عرض)\s(.*\s\d+)\s(\S+)""")
        private val SUPPORTED_SERVERS = listOf("mixdrop", "dood", "lulustream", "krakenfiles", "earnvids", "Vidbom", "Vidshare", "Govid")
        private val REGEX_SERIES = Regex("""(?:مسلسل|برنامج|انمي)\s(.+)\sالحلقة\s(\d+)""")
    }
}
