package eu.kanade.tachiyomi.animeextension.tr.anizm

import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.gdriveplayerextractor.GdrivePlayerExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.sendvidextractor.SendvidExtractor
import aniyomi.lib.sibnetextractor.SibnetExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.tr.anizm.AnizmFilters.applyFilterParams
import eu.kanade.tachiyomi.animeextension.tr.anizm.extractors.AincradExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

@Source
abstract class Anizm :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Origin", baseUrl)
        .add("Referer", "$baseUrl/")

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int) = GET(baseUrl, headers)

    private fun popularAnimeSelector() = "div.popularAnimeCarousel a.slideAnimeLink"

    private fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        title = element.selectFirst(".title")!!.text()
        thumbnail_url = element.selectFirst("img")!!.attr("src")
        element.attr("href")
            .substringBefore("-bolum-izle")
            .substringBeforeLast("-")
            .also { setUrlWithoutDomain(it) }
    }

    private fun popularAnimeNextPageSelector(): String? = null

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int) = GET("$baseUrl/anime-izle?sayfa=$page", headers)

    private fun latestUpdatesSelector() = "div#episodesMiddle div.posterBlock > a"

    private fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    private fun latestUpdatesNextPageSelector() = "div.nextBeforeButtons > div.ui > a.right:not(.disabled)"

    // =============================== Search ===============================
    private val animeList by lazy {
        client.newCall(GET("$baseUrl/getAnimeListForSearch", headers)).execute()
            .parseAs<List<SearchItemDto>>()
            .asSequence()
    }

    override fun getFilterList(): AnimeFilterList = AnizmFilters.FILTER_LIST

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.firstOrNull()?.takeIf(String::isNotBlank)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$id", filters)
        }
        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }
        val params = AnizmFilters.getSearchParameters(filters).apply {
            animeName = query
        }
        val filtered = animeList.applyFilterParams(params)
        val results = filtered.chunked(30).toList()
        val hasNextPage = results.size > page
        val currentPage = if (results.isEmpty()) {
            emptyList()
        } else {
            results[page - 1].map {
                SAnime.create().apply {
                    title = it.title
                    url = "/" + it.slug
                    thumbnail_url = baseUrl + "/storage/pcovers/" + it.thumbnail
                }
            }
        }
        return AnimesPage(currentPage, hasNextPage)
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response.asJsoup()).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val updatedAnime = if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                detailsParse(response.asJsoup()).apply { url = anime.url }
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                response.asJsoup().select(episodeListSelector()).map(::episodeFromElement).reversed()
            }
        } else {
            episodes
        }
        return SAnimeUpdate(anime = updatedAnime, episodes = updatedEpisodes)
    }

    private fun detailsParse(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst("h2.anizm_pageTitle")!!.text()
        thumbnail_url = document.selectFirst("div.infoPosterImg > img")!!.attr("abs:src")
        val infosDiv = document.selectFirst("div.anizm_boxContent")!!
        genre = infosDiv.select("span.dataValue > span.tag > span.label").eachText().joinToString()
        artist = infosDiv.selectFirst("span.dataTitle:contains(Stüdyo) + span")?.text()

        description = buildString {
            infosDiv.selectFirst("div.infoDesc")?.text()?.also(::append)

            infosDiv.select("li.dataRow:not(:has(span.ui.tag)):not(:has(div.star)) > span")
                .forEach {
                    when {
                        it.hasClass("dataTitle") -> append("\n${it.text()}: ")
                        else -> append(it.text())
                    }
                }
        }
    }

    // ============================== Episodes ==============================
    private fun episodeListSelector() = "div.episodeListTabContent div > a"

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        episode_number = element.text().filter(Char::isDigit).toFloatOrNull() ?: 1F
        name = element.text()
    }

    // ============================ Video Links =============================
    @Serializable
    data class ResponseDto(val data: String)

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val doc = response.asJsoup()

        val fansubUrls = doc.select("div#fansec > a")
            .filterSubs()
            .map { it.text().fixedFansubName() to it.attr("translator") }
            .ifEmpty {
                throw Exception("No fansubs available! Have you filtered them out?")
            }

        val chosenHosts = preferences.getStringSet(PREF_HOSTS_SELECTION_KEY, PREF_HOSTS_SELECTION_DEFAULT)!!

        val playerUrls = fansubUrls.parallelCatchingFlatMapBlocking { pair ->
            val (fansub, url) = pair
            client.newCall(GET(url, headers)).awaitSuccess()
                .parseAs<ResponseDto>()
                .data
                .let(Jsoup::parse)
                .select("a.videoPlayerButtons")
                .toList()
                .filter { host ->
                    val hostName = host.text().trim()
                    chosenHosts.any { hostName.contains(it, true) }
                }
                .map { fansub to it.attr("video").replace("/video/", "/player/") }
        }

        return playerUrls.parallelCatchingFlatMapBlocking { (fansub, url) ->
            getVideosFromUrl(url).map {
                it.copy(
                    videoTitle = "[$fansub] ${it.videoTitle}",
                )
            }
        }
    }

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    private val aincradExtractor by lazy { AincradExtractor(client, headers, baseUrl) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val gdrivePlayerExtractor by lazy { GdrivePlayerExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val sendvidExtractor by lazy { SendvidExtractor(client, headers) }
    private val sibnetExtractor by lazy { SibnetExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }

    private suspend fun getVideosFromUrl(firstUrl: String): List<Video> {
        val url = noRedirectClient.newCall(GET(firstUrl, headers)).awaitSuccess()
            .use { it.headers["location"] }
            ?: return emptyList()

        return when {
            "filemoon.sx" in url -> filemoonExtractor.videosFromUrl(url, headers = headers)

            "sendvid.com" in url -> sendvidExtractor.videosFromUrl(url)

            "video.sibnet" in url -> sibnetExtractor.videosFromUrl(url)

            "mp4upload" in url -> mp4uploadExtractor.videosFromUrl(url, headers)

            "ok.ru" in url || "odnoklassniki.ru" in url -> okruExtractor.videosFromUrl(url)

            "yourupload" in url -> yourUploadExtractor.videoFromUrl(url, headers)

            "streamtape" in url -> streamtapeExtractor.videoFromUrl(url)?.let(::listOf)

            "dood" in url -> doodExtractor.videoFromUrl(url)?.let(::listOf)

            "drive.google" in url -> {
                val newUrl = "https://gdriveplayer.to/embed2.php?link=$url"
                gdrivePlayerExtractor.videosFromUrl(newUrl, "GdrivePlayer", headers)
            }

            "uqload" in url -> uqloadExtractor.videosFromUrl(url)

            "voe.sx" in url -> voeExtractor.videosFromUrl(url)

            "anizmplayer.com" in url -> aincradExtractor.videosFromUrl(url)

            else -> null
        } ?: emptyList()
    }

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

        MultiSelectListPreference(screen.context).apply {
            key = PREF_FANSUB_SELECTION_KEY
            title = PREF_FANSUB_SELECTION_TITLE
            PREF_FANSUB_SELECTION_ENTRIES.let {
                entries = it
                entryValues = it
                setDefaultValue(it.toSet())
            }

            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_ADDITIONAL_FANSUBS_KEY
            title = PREF_ADDITIONAL_FANSUBS_TITLE
            dialogTitle = PREF_ADDITIONAL_FANSUBS_DIALOG_TITLE
            dialogMessage = PREF_ADDITIONAL_FANSUBS_DIALOG_MESSAGE
            setDefaultValue(PREF_ADDITIONAL_FANSUBS_DEFAULT)
            summary = PREF_ADDITIONAL_FANSUBS_SUMMARY

            setOnPreferenceChangeListener { _, newValue ->
                runCatching {
                    val value = newValue as String
                    Toast.makeText(screen.context, PREF_ADDITIONAL_FANSUBS_TOAST, Toast.LENGTH_LONG).show()
                    preferences.edit().putString(key, value).commit()
                }.getOrDefault(false)
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_HOSTS_SELECTION_KEY
            title = PREF_HOSTS_SELECTION_TITLE
            entries = PREF_HOSTS_SELECTION_ENTRIES
            entryValues = PREF_HOSTS_SELECTION_ENTRIES
            setDefaultValue(PREF_HOSTS_SELECTION_DEFAULT)

            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) }, // preferred quality first
                { it.videoTitle.substringBefore("]") }, // then group by fansub
                // then group by quality
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    private fun Document.toAnimesPage(
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SAnime,
    ) = AnimesPage(
        animes = select(selector).map(fromElement),
        hasNextPage = nextPageSelector?.let { selectFirst(it) } != null,
    )

    private fun String.fixedFansubName(): String = substringBefore("- BD")
        .substringBefore("Fansub")
        .substringBefore("Bağımsız")
        .trim()

    private fun Elements.filterSubs(): List<Element> {
        val allFansubs = PREF_FANSUB_SELECTION_ENTRIES
        val chosenFansubs = preferences.getStringSet(PREF_FANSUB_SELECTION_KEY, allFansubs.toSet())!!

        return toList().filter {
            val text = it.text().fixedFansubName()
            text in chosenFansubs || text !in allFansubs
        }
    }

    private val PREF_FANSUB_SELECTION_ENTRIES: Array<String> get() {
        val additional = preferences.getString(PREF_ADDITIONAL_FANSUBS_KEY, "")!!
            .split(",")
            .map { it.fixedFansubName() }
            .filter(String::isNotBlank)
            .toSet()

        return (DEFAULT_FANSUBS + additional).sorted().toTypedArray()
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private const val PREF_QUALITY_KEY = "pref_quality_key"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = PREF_QUALITY_ENTRIES

        private const val PREF_FANSUB_SELECTION_KEY = "pref_fansub_selection"
        private const val PREF_FANSUB_SELECTION_TITLE = "Enable/Disable Fansubs"
        private val DEFAULT_FANSUBS by lazy {
            setOf(
                "Adonis",
                "Akatsuki",
                "AnimeSeverler",
                "AniSekai",
                "Aoi",
                "ARE-YOU-SURE",
                "ÇeviriBükücüler",
                "DeiraSubs",
                "Güncellenecek",
                "hitokirireaper",
                "Holy",
                "Lawsonia",
                "LoliSubs",
                "LowSubs",
                "Magnum357",
                "NaoSubs",
                "Origami",
                "PijamalıKoi",
                "Tempest",
                "UragiriSubs",
                "whosgoodbadass",
                "Yuki",
                "YuushaSubs",
            )
        }

        private const val PREF_ADDITIONAL_FANSUBS_KEY = "pref_additional_fansubs_key"
        private const val PREF_ADDITIONAL_FANSUBS_TITLE = "Add custom fansubs to the selection preference"
        private const val PREF_ADDITIONAL_FANSUBS_DEFAULT = ""
        private const val PREF_ADDITIONAL_FANSUBS_DIALOG_TITLE = "Enter a list of additional fansubs, separated by a comma."
        private const val PREF_ADDITIONAL_FANSUBS_DIALOG_MESSAGE = "Example: AntichristHaters Fansub, 2cm erect subs"
        private const val PREF_ADDITIONAL_FANSUBS_SUMMARY = "You can add more fansubs to the previous preference from here."
        private const val PREF_ADDITIONAL_FANSUBS_TOAST = "Reopen the extension's preferences for it to take effect."

        private const val PREF_HOSTS_SELECTION_KEY = "pref_hosts_selection"
        private const val PREF_HOSTS_SELECTION_TITLE = "Disable/enable video hosts"
        private val PREF_HOSTS_SELECTION_ENTRIES = arrayOf(
            "Aincrad",
            "DoodStream",
            "FileMoon",
            "GDrive",
            "MP4Upload",
            "Odnoklassniki",
            "SendVid",
            "Sibnet",
            "StreamTape",
            "UQload",
            "Voe",
            "YourUpload",
        )
        private val PREF_HOSTS_SELECTION_DEFAULT by lazy { PREF_HOSTS_SELECTION_ENTRIES.toSet() }
    }
}
