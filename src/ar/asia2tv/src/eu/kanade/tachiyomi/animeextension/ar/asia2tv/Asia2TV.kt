package eu.kanade.tachiyomi.animeextension.ar.asia2tv

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Asia2TV :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/category/asian-drama/page/$page/")
        .useAsJsoup()
        .toAnimesPage()

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select("div.postmovie-photo a[title]").map(::animeFromElement)
        val hasNextPage = selectFirst("div.nav-links a.next") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        title = element.attr("title")
        thumbnail_url = element.selectFirst("img")?.absUrl("src")
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.get(searchAnimeUrl(page, query, filters))
        .useAsJsoup()
        .toAnimesPage()

    private fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): HttpUrl {
        if (query.isNotBlank()) {
            return "$baseUrl/page/$page/".toHttpUrl().newBuilder()
                .addQueryParameter("s", query)
                .build()
        }

        (if (filters.isEmpty()) getFilterList() else filters).forEach { filter ->
            when (filter) {
                is TypeList -> {
                    if (filter.state > 0) {
                        val genreN = getTypeList()[filter.state].query
                        return "$baseUrl/category/asian-drama/$genreN/page/$page/".toHttpUrl()
                    }
                }

                is StatusList -> {
                    if (filter.state > 0) {
                        val statusN = getStatusList()[filter.state].query
                        return "$baseUrl/$statusN/page/$page/".toHttpUrl()
                    }
                }

                else -> {}
            }
        }
        throw Exception("اختر فلتر")
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.select("h1 span.title").text().ifEmpty { anime.title }
        thumbnail_url = document.select("div.single-thumb-bg > img").attr("src")
        description = document.select("div.getcontent p").text()
        genre = document.select("div.box-tags a, li:contains(البلد) a").joinToString { it.text() }
        initialized = true
    }

    // ============================== Episodes ==============================
    private fun episodeListParse(document: Document): List<SEpisode> = document.select("div.loop-episode a")
        .map(::episodeFromElement)
        .distinctBy { it.url }
        .reversed()

    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        val href = element.absUrl("href")
        setUrlWithoutDomain(href)
        val slug = href.toHttpUrlOrNull()?.pathSegments?.lastOrNull { it.isNotEmpty() }.orEmpty()
        val number = (EPISODE_NUMBER_REGEX.find(slug) ?: LAST_NUMBER_REGEX.find(slug))?.groupValues?.get(1)
        name = (number ?: href.substringAfterLast("-").substringBeforeLast("/")) + " : الحلقة"
        number?.toFloatOrNull()?.let { episode_number = it }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).useAsJsoup()
        return document.select("ul.server-list-menu li").mapNotNull { element ->
            val url = element.absUrl("data-server").takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val name = element.text().ifEmpty { url.toHttpUrlOrNull()?.host ?: url }
            serverFor(url, name) ?: return@mapNotNull null
            Hoster(hosterUrl = url, hosterName = name)
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val server = serverFor(hoster.hosterUrl, hoster.hosterName) ?: return emptyList()
        return withContext(Dispatchers.IO) { server.extract(hoster.hosterUrl) }
    }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vidbomExtractor by lazy { VidBomExtractor(client) }

    private class Server(
        val keywords: List<String>,
        val names: List<String> = emptyList(),
        val extract: suspend (String) -> List<Video>,
    )

    private val servers by lazy {
        listOf(
            Server(listOf("dood", "ds2play"), listOf("dood")) { doodExtractor.videosFromUrl(it) },
            Server(listOf("ok.ru", "odnoklassniki.ru")) { okruExtractor.videosFromUrl(it) },
            Server(listOf("streamtape")) { streamtapeExtractor.videosFromUrl(it) },
            Server(STREAM_WISH_DOMAINS, listOf("wish", "lion")) { streamwishExtractor.videosFromUrl(it) },
            Server(listOf("uqload")) { uqloadExtractor.videosFromUrl(it) },
            Server(VID_BOM_DOMAINS) { vidbomExtractor.videosFromUrl(it) },
            Server(listOf("youdbox", "yodbox"), extract = ::yodboxVideos),
        )
    }

    private fun serverFor(url: String, name: String): Server? = servers.firstOrNull { server -> server.keywords.any(url::contains) }
        ?: servers.firstOrNull { server -> server.names.any { name.contains(it, ignoreCase = true) } }

    private suspend fun yodboxVideos(url: String): List<Video> {
        val doc = client.get(url).useAsJsoup()
        val videoUrl = doc.selectFirst("source")?.attr("abs:src") ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "Yodbox: mirror"))
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString("preferred_quality", null) ?: return this
        return sortedByDescending { it.hosterName.contains(server, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", null)
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle.contains(quality)) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("الفلترات مش هتشتغل لو بتبحث او وهي فاضيه"),
        TypeList(typesName),
        StatusList(statusesName),
    )

    private class TypeList(types: Array<String>) : AnimeFilter.Select<String>("نوع الدراما", types)
    private data class Type(val name: String, val query: String)
    private val typesName = getTypeList().map {
        it.name
    }.toTypedArray()

    private class StatusList(statuse: Array<String>) : AnimeFilter.Select<String>("حالة الدراما", statuse)
    private data class Status(val name: String, val query: String)
    private val statusesName = getStatusList().map {
        it.name
    }.toTypedArray()

    private fun getTypeList() = listOf(
        Type("اختر", ""),
        Type("الدراما الكورية", "korean"),
        Type("الدراما اليابانية", "japanese"),
        Type("الدراما الصينية والتايوانية", "chinese-taiwanese"),
        Type("الدراما التايلاندية", "thai"),
        Type("برامج الترفيه", "kshow"),
    )

    private fun getStatusList() = listOf(
        Status("أختر", ""),
        Status("يبث حاليا", "status/ongoing-drama"),
        Status("الدراما المكتملة", "completed-dramas"),
        Status("الدراما القادمة", "status/upcoming-drama"),

    )

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality & Server"
            entries = arrayOf("StreamTape", "DooDStream", "1080p", "720p", "480p", "360p")
            entryValues = arrayOf("StreamTape", "Dood", "1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(videoQualityPref)
    }

    // ============================= Utilities ==============================
    companion object {
        private val STREAM_WISH_DOMAINS by lazy { listOf("wishfast", "fviplions", "filelions", "streamwish", "dwish") }
        private val VID_BOM_DOMAINS by lazy { listOf("vidbam", "vadbam", "vidbom", "vidbm") }
        private val EPISODE_NUMBER_REGEX = Regex("""الحلقة-(\d+)""")
        private val LAST_NUMBER_REGEX = Regex("""(\d+)\D*$""")
    }
}
