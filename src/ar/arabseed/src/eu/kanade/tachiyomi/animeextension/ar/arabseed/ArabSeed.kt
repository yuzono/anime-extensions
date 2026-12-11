package eu.kanade.tachiyomi.animeextension.ar.arabseed

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class ArabSeed :
    AniSource(),
    ConfigurableAnimeSource {

    // TODO: Check frequency of url changes to potentially
    // add back overridable baseurl preference

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", baseUrl)

    private val preferences by getPreferencesLazy()

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/movies/?offset=$page").useAsJsoup().toAnimesPage()

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select(ANIME_SELECTOR).map(::animeFromElement)
        return AnimesPage(animes, selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.selectFirst("div.BlockName > h4")!!.text()
        thumbnail_url = element.selectFirst("div.Poster img")!!.attr("data-src")
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$baseUrl/find/?find=$query&offset=$page"
        } else {
            val filterList = if (filters.isEmpty()) getFilterList() else filters
            val category = filterList.firstInstance<TypeFilter>().toUriPart()
            if (category.isEmpty()) throw Exception("اختر فلتر")

            "$baseUrl/category/$category"
        }
        return client.get(url).useAsJsoup().toAnimesPage()
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.Poster img")!!.let { img ->
            img.attr("abs:data-src")
                .ifEmpty { img.attr("abs:data-lazy-src") }
                .ifEmpty { img.attr("abs:src") }
        }
        title = document.selectFirst("div.BreadCrumbs ol li:last-child a span")!!
            .text()
            .replace(" مترجم", "").replace("فيلم ", "")
        genre = document.select("div.MetaTermsInfo  > li:contains(النوع) > a").eachText().joinToString()
        description = document.selectFirst("div.StoryLine p")!!.text()
        status = when {
            document.location().contains("/selary/") -> SAnime.UNKNOWN
            else -> SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> {
        val episodes = document.select(EPISODE_SELECTOR)
        return when {
            episodes.isEmpty() -> {
                SEpisode.create().apply {
                    setUrlWithoutDomain(document.location())
                    name = "مشاهدة"
                }.let(::listOf)
            }

            else -> episodes.map(::episodeFromElement)
        }
    }

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        name = element.text()
        episode_number = element.selectFirst("em")?.text()?.toFloatOrNull() ?: 0F
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        val watchUrl = document.selectFirst("a.watchBTn")!!.attr("href")
        val watchDocument = client.get(watchUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        return watchDocument.select(SERVER_SELECTOR).mapNotNull { element ->
            val url = element.attr("data-link")
            // Servers no extractor supports used to yield no videos, so leave them out
            if (serverOf(url) == null) return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = element.text().ifEmpty { url.toHttpUrlOrNull()?.host ?: url })
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val quality = hoster.hosterName
        // Dood and Voe block, so keep them off the caller's thread
        return withContext(Dispatchers.IO) {
            when (serverOf(url)) {
                Server.REVIEWTECH -> {
                    val document = client.get(url).useAsJsoup()
                    val videoUrl = document.selectFirst("source")!!.attr("abs:src")
                    listOf(Video(videoUrl = videoUrl, videoTitle = quality + "p"))
                }

                Server.DOOD -> doodExtractor.videosFromUrl(url)
                Server.STREAMWISH -> streamwishExtractor.videosFromUrl(url)
                Server.VOE -> voeExtractor.videosFromUrl(url)
                null -> emptyList()
            }
        }
    }

    private enum class Server { REVIEWTECH, DOOD, STREAMWISH, VOE }

    private fun serverOf(url: String): Server? = when {
        "reviewtech" in url || "reviewrate" in url -> Server.REVIEWTECH
        "dood" in url -> Server.DOOD
        "fviplions" in url || "wish" in url -> Server.STREAMWISH
        "voe.sx" in url -> Server.VOE
        else -> null
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("الفلترات مش هتشتغل لو بتبحث او وهي فاضيه"),
        TypeFilter(),
    )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class TypeFilter :
        UriPartFilter(
            "نوع الفلم",
            arrayOf(
                Pair("أختر", ""),
                Pair("افلام عربي", "arabic-movies-5/"),
                Pair("افلام اجنبى", "foreign-movies3/"),
                Pair("افلام اسيوية", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d8%b3%d9%8a%d9%88%d9%8a%d8%a9/"),
                Pair("افلام هندى", "indian-movies/"),
                Pair("افلام تركية", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%aa%d8%b1%d9%83%d9%8a%d8%a9/"),
                Pair("افلام انيميشن", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d9%86%d9%8a%d9%85%d9%8a%d8%b4%d9%86/"),
                Pair("افلام كلاسيكيه", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d9%83%d9%84%d8%a7%d8%b3%d9%8a%d9%83%d9%8a%d9%87/"),
                Pair("افلام مدبلجة", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d9%85%d8%af%d8%a8%d9%84%d8%ac%d8%a9/"),
                Pair("افلام Netfilx", "netfilx/افلام-netfilx/"),
                Pair("مسلسلات عربي", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b9%d8%b1%d8%a8%d9%8a/"),
                Pair("مسلسلات اجنبي", "foreign-series/"),
                Pair("مسلسلات تركيه", "turkish-series-1/"),
                Pair("برامج تلفزيونية", "%d8%a8%d8%b1%d8%a7%d9%85%d8%ac-%d8%aa%d9%84%d9%81%d8%b2%d9%8a%d9%88%d9%86%d9%8a%d8%a9/"),
                Pair("مسلسلات كرتون", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d9%83%d8%b1%d8%aa%d9%88%d9%86/"),
                Pair("مسلسلات رمضان 2019", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2019/"),
                Pair("مسلسلات رمضان 2020", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2020-hd/"),
                Pair("مسلسلات رمضان 2021", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2021/"),
                Pair("مسلسلات Netfilx", "netfilx/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-netfilz/"),
            ),
        )

    // =============================== Preferences ===============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    // ============================= Utilities ==============================
    companion object {
        private const val ANIME_SELECTOR = "ul.Blocks-UL div.MovieBlock a"
        private const val NEXT_PAGE_SELECTOR = "ul.page-numbers li a.next"
        private const val EPISODE_SELECTOR = "div.ContainerEpisodesList a"
        private const val SERVER_SELECTOR = "div.containerServers ul li"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES by lazy {
            PREF_QUALITY_ENTRIES.map { it.substringBefore("p") }.toTypedArray()
        }
    }
}
