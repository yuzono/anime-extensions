package eu.kanade.tachiyomi.animeextension.en.fullraces

import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.youtubeextractor.YoutubeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Fullraces :
    AniSource(),
    ConfigurableAnimeSource {

    // The site only lists its replays by date
    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getCategory("/", page)

    private suspend fun getCategory(path: String, page: Int): AnimesPage {
        val pageSuffix = when {
            page == 1 -> ""
            path.startsWith("/watch/") -> "-$page"
            else -> "?page$page"
        }
        val document = client.get("$baseUrl$path$pageSuffix").useAsJsoup()
        return document.toAnimesPage(".short_item", "h3 a")
    }

    private fun Document.toAnimesPage(itemSelector: String, titleSelector: String) = AnimesPage(
        animes = select(itemSelector).map { it.toSAnime(titleSelector) },
        hasNextPage = selectFirst("a.swchItem-next") != null,
    )

    private fun Element.toSAnime(titleSelector: String) = SAnime.create().apply {
        val link = selectFirst(titleSelector)!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.text()
        thumbnail_url = selectFirst("img")?.absUrl("src")
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getCategory(filters.firstInstanceOrNull<CategoryFilter>()?.path ?: "/", page)

        val url = "$baseUrl/search/".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("p", page.toString())
            .build()
        return client.get(url).useAsJsoup().toAnimesPage(".statvidp", ".eTitle a")
    }

    override fun getFilterList(): AnimeFilterList = getFullracesFilters()

    // ===================== Anime Details & Episodes =======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        val racePage = document.parseRacePage()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnimeDetails(anime, racePage) else anime,
            episodes = if (fetchEpisodes) racePage.toEpisodeList(anime) else episodes,
        )
    }

    private fun Document.toSAnimeDetails(anime: SAnime, racePage: RacePage) = SAnime.create().apply {
        url = anime.url
        title = racePage.title
        thumbnail_url = selectFirst(".full_img img")?.absUrl("src") ?: anime.thumbnail_url
        genre = selectFirst(".e-category a.entAllCats")?.text()
        description = racePage.details.joinToString("\n").ifEmpty { null }

        // The sessions of a race weekend are added to its page one by one
        val lastSession = racePage.sessions.maxOfOrNull { racePage.dateOf(it) } ?: 0L
        val isRecent = System.currentTimeMillis() - lastSession < 7.days.inWholeMilliseconds
        status = if (isRecent) SAnime.ONGOING else SAnime.COMPLETED
    }

    private fun RacePage.toEpisodeList(anime: SAnime): List<SEpisode> {
        // Pages with dated sessions list the latest first, except for a few that follow the weekend's order
        val dates = sessions.map { it.name.toDate() }.filter { it != 0L }
        val isNewestFirst = dates.isNotEmpty() && dates.first() >= dates.last()
        val oldestFirst = if (isNewestFirst) sessions.reversed() else sessions
        return oldestFirst.mapIndexed { index, session ->
            SEpisode.create().apply {
                url = "${anime.url}#${session.key}"
                name = session.name
                episode_number = index + 1F
                date_upload = dateOf(session)
            }
        }.reversed()
    }

    private fun RacePage.dateOf(session: Session): Long = sequenceOf(session.name, title)
        .plus(details)
        .map { it.toDate() }
        .firstOrNull { it != 0L }
        ?: 0L

    private fun String.toDate(): Long {
        val date = MONTH_FIRST_REGEX.find(this)?.destructured?.let { (month, day, year) -> "$day $month $year" }
            ?: DAY_FIRST_REGEX.find(this)?.value
        // The app can load the details and the episodes at the same time
        return synchronized(dateFormat) { dateFormat.tryParse(date) }
    }

    private val dateFormat = SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = getEpisodeUrl(episode).toHttpUrl()
        val session = client.get(url).useAsJsoup().parseRacePage().sessions.find { it.key == url.fragment }
            ?: throw Exception("The site changed this page, refresh the episode list")

        val excludedServers = preferences.getStringSet(PREF_EXCLUDED_KEY, emptySet())!!
        val names = mutableMapOf<String, Int>()
        return session.players.filterNot { it.server.label in excludedServers }.map { player ->
            val name = listOf(player.server.label, player.note).filter(String::isNotEmpty).joinToString(" - ")
            val count = names.merge(name, 1, Int::plus)!!
            Hoster(
                hosterUrl = player.url,
                hosterName = if (count > 1) "$name ($count)" else name,
            )
        }
    }

    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val youtubeExtractor by lazy { YoutubeExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        when (Server.fromUrl(url)) {
            Server.OKRU -> okruExtractor.videosFromUrl(url)
            Server.DAILYMOTION -> dailymotionExtractor.videosFromUrl(url)
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.replace("/d/", "/e/"), "Filemoon - ", headers)
            Server.VIDARA -> vidaraExtractor.videosFromUrl(url)
            Server.YOUTUBE -> youtubeExtractor.videosFromUrl(url)
            null -> emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.startsWith(server) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
        screen.addSetPreference(
            key = PREF_EXCLUDED_KEY,
            title = "Hidden servers",
            default = emptySet(),
            summary = "Servers to leave out of the server list",
            entries = SERVERS,
            entryValues = SERVERS,
        )
    }

    companion object {
        private val MONTH_FIRST_REGEX = Regex("""([A-Z][a-z]+),? (\d{1,2}),? (\d{4})""")
        private val DAY_FIRST_REGEX = Regex("""\d{1,2} [A-Z][a-z]+ \d{4}""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private val SERVERS = Server.entries.map { it.label }

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = Server.OKRU.label

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")

        private const val PREF_EXCLUDED_KEY = "hidden_servers"
    }
}
