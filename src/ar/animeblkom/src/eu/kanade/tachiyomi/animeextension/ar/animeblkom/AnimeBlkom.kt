package eu.kanade.tachiyomi.animeextension.ar.animeblkom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeBlkom :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder()
        .add("referer", baseUrl)

    private val preferences by getPreferencesLazy()

    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/animes-list/?sort_by=rate&page=$page", headers)
        .use { it.asJsoup().toAnimesPage() }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("page", page.toString())
                .build()
        } else {
            filters
                .filterIsInstance<TypeList>()
                .firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { filter ->
                    val genreN = getTypeList()[filter.state].query
                    "$baseUrl/$genreN?page=$page".toHttpUrl()
                }
                ?: throw Exception("اختر فلتر")
        }
        return client.get(url, headers).use { it.asJsoup().toAnimesPage() }
    }

    private fun Document.toAnimesPage() = AnimesPage(
        select(ANIME_SELECTOR).map(::animeFromElement),
        selectFirst(NEXT_PAGE_SELECTOR) != null,
    )

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        val img = element.selectFirst("img")!!
        thumbnail_url = img.attr("abs:data-original")
        title = img.attr("alt").removeSuffix(" poster")
        setUrlWithoutDomain(element.absUrl("href"))
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(getAnimeUrl(anime), headers, CacheControl.FORCE_NETWORK)
            .use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.poster img")!!.attr("abs:data-original")
        title = document.selectFirst("div.name span h1")!!.ownText()
        genre = document.select("p.genres a").joinToString { it.text() }
        description = document.selectFirst("div.story p, div.story")?.text()
        author = document.selectFirst("div:contains(الاستديو) span > a")?.text()
        status = document.selectFirst("div.info-table div:contains(حالة الأنمي) span.info")?.text()?.let {
            when {
                it.contains("مستمر") -> SAnime.ONGOING
                it.contains("مكتمل") || it.contains("منتهي") -> SAnime.COMPLETED
                else -> null
            }
        } ?: SAnime.UNKNOWN
        artist = document.selectFirst("div:contains(المخرج) > span.info")?.text()?.takeIf { it != "-" }
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> {
        val elements = document.select(EPISODE_SELECTOR)
        if (elements.isEmpty()) {
            return oneEpisodeParse(document)
        }
        return elements.map(::episodeFromElement).reversed()
    }

    private fun oneEpisodeParse(document: Document): List<SEpisode> = SEpisode.create().apply {
        setUrlWithoutDomain(document.location())
        episode_number = 1F
        name = document.selectFirst("div.name.col-xs-12 span h1")!!.text()
    }.let(::listOf)

    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))

        val eptitle = element.selectFirst("span:nth-child(3)")!!.text()
        val epNum = eptitle.filter { it.isDigit() }
        episode_number = when {
            epNum.isNotEmpty() -> epNum.toFloatOrNull() ?: 1F
            else -> 1F
        }
        name = eptitle + " :" + element.selectFirst("span:nth-child(1)")!!.text()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), headers, CacheControl.FORCE_NETWORK)
            .use { it.asJsoup() }
        return document.select("span.server a").mapNotNull { element ->
            if (element.attr("data-src").isBlank()) return@mapNotNull null
            val url = element.absUrl("data-src").replace("http://", "https://")
                .takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = element.text()
            Hoster(hosterUrl = url, hosterName = name).takeIf { serverType(url, name) != null }
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when (serverType(url, hoster.hosterName)) {
            ServerType.BLKOM -> client.get(url, headers)
                .use { it.asJsoup() }
                .select("source")
                .mapNotNull(::videoFromElement)

            ServerType.OKRU -> okruExtractor.videosFromUrl(url)

            ServerType.MP4UPLOAD -> withContext(Dispatchers.IO) {
                mp4uploadExtractor.videosFromUrl(url, headers)
            }

            null -> emptyList()
        }
    }

    private enum class ServerType { BLKOM, OKRU, MP4UPLOAD }

    private fun serverType(url: String, name: String): ServerType? = when {
        ".vid4up" in url || "Blkom" in name -> ServerType.BLKOM
        "ok.ru" in url -> ServerType.OKRU
        "mp4upload" in url -> ServerType.MP4UPLOAD
        else -> null
    }

    private fun videoFromElement(element: Element): Video? {
        if (element.attr("src").isBlank()) return null
        val videoUrl = element.absUrl("src").takeIf { it.isNotEmpty() } ?: return null
        return Video(videoUrl = videoUrl, videoTitle = "Blkom - " + element.attr("label"), headers = headers)
    }

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("الفلترات مش هتشتغل لو بتبحث او وهي فاضيه"),
        TypeList(typesName),
    )

    private class TypeList(types: Array<String>) : AnimeFilter.Select<String>("نوع الأنمي", types)
    private data class Type(val name: String, val query: String)
    private val typesName = getTypeList().map {
        it.name
    }.toTypedArray()

    private fun getTypeList() = listOf(
        Type("اختر", ""),
        Type("قائمة الأنمي", "anime-list"),
        Type(" قائمة المسلسلات ", "series-list"),
        Type(" قائمة الأفلام ", "movie-list"),
        Type(" قائمة الأوفا ", "ova-list"),
        Type(" قائمة الأونا ", "ona-list"),
        Type(" قائمة الحلقات خاصة ", "special-list"),
    )

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    companion object {
        private const val ANIME_SELECTOR = "div.contents div.poster > a"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination li.page-item a[rel=next]"
        private const val EPISODE_SELECTOR = "ul.episodes-links li a"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "240p")
    }
}
