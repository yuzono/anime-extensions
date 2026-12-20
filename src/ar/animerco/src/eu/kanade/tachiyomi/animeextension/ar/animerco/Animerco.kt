package eu.kanade.tachiyomi.animeextension.ar.animerco

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.gdriveplayerextractor.GdrivePlayerExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidbomextractor.VidBomExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.ar.animerco.extractors.SharedExtractor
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
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.math.roundToInt

@Source
abstract class Animerco :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/trending/page/$page/").useAsJsoup().toAnimesPage()

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        thumbnail_url = element.absUrl("data-src")
        title = element.attr("title")
    }

    private fun Document.toAnimesPage(): AnimesPage {
        val animes = select(ANIME_SELECTOR).map(::animeFromElement)
        return AnimesPage(animes, selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get("$baseUrl/page/$page/?s=").useAsJsoup().toAnimesPage()

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("page")
            addPathSegment(page.toString())
            addPathSegment("")
            addQueryParameter("s", query)
            filters.forEach { filter ->
                when (filter) {
                    is GenreFilter -> {
                        if (filter.toUriPart().isNotBlank()) {
                            addQueryParameter("genres", filter.toUriPart())
                        }
                    }

                    is YearFilter -> {
                        if (filter.state.isNotBlank()) {
                            addQueryParameter("dtyear", filter.state)
                        }
                    }

                    else -> {}
                }
            }
        }.build()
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
        // a.poster now only marks the season cards, so the title and cover come from the page header
        title = document.selectFirst("div.media-title h1")!!.text()
        thumbnail_url = document.selectFirst("div.anime-card div.image")?.absUrl("data-src")?.ifEmpty { null }
            ?: document.selectFirst("meta[property=og:image]")?.absUrl("content")

        val infosDiv = document.selectFirst("ul.media-info")
        author = infosDiv?.select("li:contains(الشبكات) a")
            ?.eachText()
            ?.joinToString()
            ?.takeIf(String::isNotBlank)
        artist = infosDiv?.select("li:contains(الأستوديو) a")
            ?.eachText()
            ?.joinToString()
            ?.takeIf(String::isNotBlank)
        genre = document.select("div.media-story div.genres a")
            .eachText()
            .distinct()
            .joinToString()

        description = buildString {
            document.selectFirst(".media-rating .score")?.let {
                append(fancyScore(it.text()))
            }
            document.selectFirst("div.media-story p")?.also {
                append(it.text())
            }
            // On movie pages this heading is a tagline, not another title
            document.selectFirst("div.media-title > h3")?.takeUnless { document.location().contains("/movies/") }?.also {
                append("\n\nAlternative title: " + it.text())
            }
        }

        status = document.select("ul.episodes-lists a.title > span.badge")
            .eachText()
            .let { items ->
                when {
                    items.isEmpty() -> if (document.location().contains("/movies/")) SAnime.COMPLETED else SAnime.UNKNOWN
                    items.all { it.contains("مكتمل") } -> SAnime.COMPLETED
                    items.any { it.contains("يعرض الأن") } -> SAnime.ONGOING
                    else -> SAnime.UNKNOWN
                }
            }
    }

    private fun fancyScore(score: String): String = score.toFloatOrNull()?.div(2f)
        ?.roundToInt()
        ?.let {
            buildString {
                append("★".repeat(it))
                if (it < 5) append("☆".repeat(5 - it))
                append(" $score\n")
            }
        } ?: ""

    // ============================== Episodes ==============================
    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        if (document.location().contains("/movies/")) {
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(document.location())
                    episode_number = 1F
                    name = "فيلم" // Movie
                },
            )
        }

        // Fail the update if a season fails: a list without it would make the app drop its episodes
        return document.select(EPISODE_SELECTOR).parallelFlatMap { el ->
            val doc = client.get(el.absUrl("href"), CacheControl.FORCE_NETWORK).useAsJsoup()
            val seasonName = doc.selectFirst("div.media-title h1")?.text() ?: "Season"
            // Specials are season 0 here, and their titles don't end in a number
            val seasonNum = el.parent()?.attr("data-number")?.toIntOrNull()
                ?: seasonName.substringAfterLast(" ").toIntOrNull()
                ?: 1
            // Seasons and their episodes are listed oldest first
            doc.select(EPISODE_SELECTOR).map {
                episodeFromElement(it, seasonName, seasonNum)
            }
        }.reversed()
    }

    private fun episodeFromElement(element: Element, seasonName: String, seasonNum: Int) = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val epText = element.selectFirst("h3")?.ownText() ?: "Episode"
        name = "$epText - $seasonName"
        // Titles can follow the number ("الحلقة 23: …"), so take the first number only
        val epNum = EPISODE_NUMBER_REGEX.find(epText)?.value.orEmpty()
        // good luck trying to track this xD
        episode_number = "$seasonNum.${epNum.padStart(3, '0')}".toFloatOrNull() ?: 1F
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        val siteHost = baseUrl.toHttpUrl().host
        // Each server links a signed player page. It either embeds the hoster, whose url says which
        // extractor to use (servers no extractor supports are left out), or plays the site's own
        // Vidrco streams
        return document.select(SERVER_SELECTOR).parallelCatchingMapNotNull { player ->
            val name = player.selectFirst("span.server")?.text()
            val playerUrl = player.absUrl("data-embed-url").toHttpUrlOrNull()
                ?.takeIf { it.host == siteHost }
                ?.toString()
                ?: return@parallelCatchingMapNotNull null
            val page = client.get(playerUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
            val url = page.selectFirst("iframe[src]")?.absUrl("src")?.ifEmpty { null }
            if (url == null) {
                val videos = siteVideos(page, name ?: "Vidrco")
                if (videos.isEmpty()) return@parallelCatchingMapNotNull null
                return@parallelCatchingMapNotNull Hoster(hosterUrl = playerUrl, hosterName = name ?: "Vidrco", videoList = videos)
            }
            if (serverOf(url, name.orEmpty()) == null) return@parallelCatchingMapNotNull null
            Hoster(hosterUrl = url, hosterName = name ?: url.toHttpUrlOrNull()?.host ?: url)
        }
    }

    private fun siteVideos(page: Document, name: String): List<Video> {
        // The streams only answer with the site as Referer
        val videoHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        val variants = page.selectFirst("mirai-quality-group[data-variants]")
            ?.attr("data-variants")
            ?.let { runCatching { it.parseAs<List<VariantDto>>() }.getOrNull() }
            .orEmpty()
        if (variants.isNotEmpty()) {
            return variants.map { Video(videoUrl = it.file, videoTitle = "$name: ${it.label}", headers = videoHeaders) }
        }
        val src = page.selectFirst("video#mirai-video")?.absUrl("src")?.ifEmpty { null } ?: return emptyList()
        return listOf(Video(videoUrl = src, videoTitle = name, headers = videoHeaders))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        // Vidrco servers come with their videos
        hoster.videoList?.let { return it }
        val url = hoster.hosterUrl
        // Most of these extractors block, so keep them off the caller's thread
        return withContext(Dispatchers.IO) {
            when (serverOf(url, hoster.hosterName)) {
                Server.OKRU -> okruExtractor.videosFromUrl(url)
                Server.MP4UPLOAD -> mp4uploadExtractor.videosFromUrl(url, headers)
                Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)
                Server.YOURUPLOAD -> yourUploadExtractor.videoFromUrl(url, headers)
                Server.DOOD -> doodExtractor.videoFromUrl(url)?.let(::listOf).orEmpty()
                Server.GDRIVE -> {
                    val newUrl = "https://gdriveplayer.to/embed2.php?link=$url"
                    gdrivePlayerExtractor.videosFromUrl(newUrl, "GdrivePlayer", headers)
                }
                Server.STREAMTAPE -> streamTapeExtractor.videoFromUrl(url)?.let(::listOf).orEmpty()
                Server.SHARED -> sharedExtractor.videoFromUrl(url)?.let(::listOf).orEmpty()
                Server.UQLOAD -> uqloadExtractor.videosFromUrl(url)
                Server.VIDBOM -> vidBomExtractor.videosFromUrl(url)
                null -> emptyList()
            }
        }
    }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val gdrivePlayerExtractor by lazy { GdrivePlayerExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val sharedExtractor by lazy { SharedExtractor(client, headers) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val vidBomExtractor by lazy { VidBomExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }

    private enum class Server { OKRU, MP4UPLOAD, STREAMWISH, YOURUPLOAD, DOOD, GDRIVE, STREAMTAPE, SHARED, UQLOAD, VIDBOM }

    private fun serverOf(url: String, name: String): Server? = when {
        "ok.ru" in url -> Server.OKRU
        "mp4upload" in url -> Server.MP4UPLOAD
        "wish" in url || "wish" in name.lowercase() -> Server.STREAMWISH
        "yourupload" in url -> Server.YOURUPLOAD
        "dood" in url -> Server.DOOD
        "drive.google" in url -> Server.GDRIVE
        "streamtape" in url -> Server.STREAMTAPE
        "4shared" in url -> Server.SHARED
        "uqload" in url -> Server.UQLOAD
        VIDBOM_DOMAINS.any(url::contains) -> Server.VIDBOM
        else -> null
    }

    @Serializable
    private class VariantDto(
        val file: String,
        val label: String,
    )

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenreFilter(genresList),
        YearFilter(),
    )

    private class GenreFilter(val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>("التصنيفات", vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    class YearFilter : AnimeFilter.Text("السنوات") // Years

    private val genresList = arrayOf(
        "التصنيفات" to "",
        "أكشن" to "action",
        "أوفا" to "ova",
        "إثارة" to "thriller",
        "إيتشي" to "ecchi",
        "السفر عبر الزمن" to "time-travel",
        "بوليسي" to "police",
        "تاريخي" to "historical",
        "تحقيقات" to "detective",
        "تشويق" to "suspense",
        "جريمة" to "crime",
        "جنون" to "dementia",
        "جوسي" to "josei",
        "حريم" to "harem",
        "حياة العمل" to "work-life",
        "خارق للطبيعة" to "supernatural",
        "خيال" to "fantasy",
        "خيال علمي" to "science-fiction",
        "خيال علمي وفانتازيا" to "sci-fi-fantasy",
        "دراما" to "drama",
        "دموي" to "gore",
        "ذواق" to "gourmet",
        "رعب" to "horror",
        "رومانسي" to "romance",
        "رياضي" to "sports",
        "ساخر" to "parody",
        "ساموراي" to "samurai",
        "سباق" to "racing",
        "سحر" to "magic",
        "سينين" to "seinen",
        "شريحة من الحياة" to "slice-of-life",
        "شوجو" to "shoujo",
        "شونين" to "shounen",
        "شونين آي" to "shounen-ai",
        "شياطين" to "demons",
        "طبي" to "medical",
        "طليعية" to "avant-garde",
        "عسكري" to "military",
        "غموض" to "mystery",
        "فضاء" to "space",
        "فنون تعبيرية" to "performing-arts",
        "فنون تمثيلية" to "performing-arts-2",
        "فنون قتالية" to "martial-arts",
        "قوة خارقة" to "super-power",
        "كوميدي" to "comedy",
        "لعبة" to "game",
        "لعبة استراتيجية" to "strategy-game",
        "مدرسي" to "school",
        "مصاصي دماء" to "vampire",
        "مغامرة" to "adventure",
        "موسيقي" to "music",
        "ميثولوجيا" to "mythology",
        "ميكا" to "mecha",
        "نفسي" to "psychological",
    )

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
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
    private val preferredQuality get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = when (preferredQuality) {
            "Doodstream" -> Server.DOOD
            "StreamTape" -> Server.STREAMTAPE
            else -> return this
        }
        return sortedByDescending { serverOf(it.hosterUrl, it.hosterName) == server }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferredQuality
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    companion object {
        private const val ANIME_SELECTOR = "div.media-block > div > a.image"
        private const val NEXT_PAGE_SELECTOR = "ul.pagination li:last-child a:has(svg)"
        private const val EPISODE_SELECTOR = "ul.episodes-lists li a:has(h3)"
        private const val SERVER_SELECTOR = "ul.server-list > li > a"

        private val EPISODE_NUMBER_REGEX = Regex("""\d+""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p", "Doodstream", "StreamTape")
        private val PREF_QUALITY_VALUES = arrayOf("1080", "720", "480", "360", "Doodstream", "StreamTape")

        private val VIDBOM_DOMAINS = listOf(
            "vidbom.com", "vidbem.com", "vidbm.com", "vedpom.com",
            "vedbom.com", "vedbom.org", "vadbom.com",
            "vidbam.org", "myviid.com", "myviid.net",
            "myvid.com", "vidshare.com", "vedsharr.com",
            "vedshar.com", "vedshare.com", "vadshar.com", "vidshar.org",
        )
    }
}
