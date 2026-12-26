package eu.kanade.tachiyomi.animeextension.id.otakudesu

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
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
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parallelMapNotNullBlocking
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class OtakuDesu :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.useAsJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) document.select(EPISODE_LIST_SELECTOR).map(::episodeFromElement) else episodes,
            )
        }
    }

    private fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        val info = document.selectFirst("div.infozingle")!!
        title = info.getInfo("Judul") ?: ""
        genre = info.getInfo("Genre")
        status = parseStatus(info.getInfo("Status"))
        artist = info.getInfo("Studio")
        author = info.getInfo("Produser")

        description = buildString {
            info.getInfo("Japanese", false)?.also { append("$it\n") }
            info.getInfo("Skor", false)?.also { append("$it\n") }
            info.getInfo("Total Episode", false)?.also { append("$it\n") }
            append("\n\nSynopsis:\n")
            document.select("div.sinopc > p").eachText().forEach { append("$it\n\n") }
        }
    }

    private fun parseStatus(statusString: String?): Int = when (statusString) {
        "Ongoing" -> SAnime.ONGOING
        "Completed" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    private val nameRegex by lazy { ".+?(?=Episode)|\\sSubtitle.+".toRegex() }
    private fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        val link = element.selectFirst("span > a")!!
        val text = link.text()
        episode_number = text.substringAfter("Episode ")
            .substringBefore(" ")
            .toFloatOrNull() ?: 1F
        setUrlWithoutDomain(link.attr("href"))
        name = text.replace(nameRegex, "")
        date_upload = element.selectFirst("span.zeebr")?.text().let(DATE_FORMATTER::tryParse)
    }

    private fun episodeListSelector() = EPISODE_LIST_SELECTOR

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(GET("$baseUrl/ongoing-anime/page/$page", headers)).awaitSuccess().use { response ->
        response.useAsJsoup().let { document ->
            AnimesPage(
                document.select(LATEST_SELECTOR).map(::latestUpdatesFromElement),
                document.selectFirst(LATEST_NEXT_PAGE_SELECTOR) != null,
            )
        }
    }

    private fun latestUpdatesFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        thumbnail_url = element.selectFirst("img")!!.attr("src")
        title = element.selectFirst("h2")!!.text()
    }

    private fun latestUpdatesNextPageSelector() = LATEST_NEXT_PAGE_SELECTOR

    private fun latestUpdatesSelector() = LATEST_SELECTOR

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/complete-anime/page/$page", headers)).awaitSuccess().use { response ->
        response.useAsJsoup().let { document ->
            AnimesPage(
                document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement),
                document.selectFirst(latestUpdatesNextPageSelector()) != null,
            )
        }
    }

    // =============================== Search ===============================
    private fun searchAnimeFromElement(element: Element, ui: String): SAnime = SAnime.create().apply {
        when (ui) {
            "search" -> {
                val link = element.selectFirst("h2 > a")!!
                setUrlWithoutDomain(link.attr("href"))
                title = link.text().replace(" Subtitle Indonesia", "")
                thumbnail_url = element.selectFirst("img")!!.attr("src")
            }

            else -> {
                val link = element.selectFirst(".col-anime-title > a")!!
                setUrlWithoutDomain(link.attr("href"))
                title = link.text()
                thumbnail_url = element.selectFirst(".col-anime-cover > img")!!.attr("src")
            }
        }
    }

    private fun searchAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        return when {
            query.isNotBlank() -> GET("$baseUrl/?s=$query&post_type=anime")
            genreFilter.state != 0 -> GET("$baseUrl/genres/${genreFilter.toUriPart()}/page/$page")
            else -> GET("$baseUrl/complete-anime/page/$page")
        }
    }

    private fun searchAnimeSelector() = "#venkonten > div > div.venser > div > div > ul > li"
    private val genreSelector = ".col-anime"

    private fun searchParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()

        val ui = when {
            document.selectFirst(genreSelector) == null -> "search"
            document.selectFirst(searchAnimeSelector()) == null -> "genres"
            else -> "unknown"
        }

        val animes = when (ui) {
            "genres" -> document.select(genreSelector).map { searchAnimeFromElement(it, ui) }
            "search" -> document.select(searchAnimeSelector()).map { searchAnimeFromElement(it, ui) }
            else -> document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement)
        }

        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null

        return AnimesPage(animes, hasNextPage)
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val doc = response.useAsJsoup()
        val script = doc.selectFirst("script:containsData({action:)")!!
            .data()

        val nonceAction = script.substringAfter("{action:\"").substringBefore('"')
        val action = script.substringAfter("action:\"").substringBefore('"')

        val nonce = getNonce(nonceAction)

        return doc.select(VIDEO_LIST_SELECTOR)
            .parallelMapNotNullBlocking {
                runCatching { getEmbedLinks(it, action, nonce) }.getOrNull()
            }
            .parallelCatchingFlatMapBlocking {
                getVideosFromEmbed(it.first, it.second)
            }
    }

    private suspend fun getEmbedLinks(element: Element, action: String, nonce: String): Pair<String, String> {
        val decodedData = element.attr("data-content").b64Decode()
            .drop(1)
            .dropLast(1)

        val (id, mirror, quality) = decodedData.split(",").map {
            it.substringAfter(":").replace("\"", "")
        }

        val form = FormBody.Builder().apply {
            add("id", id)
            add("i", mirror)
            add("q", quality)
            add("nonce", nonce)
            add("action", action)
        }.build()

        val doc = client.newCall(POST("$baseUrl/wp-admin/admin-ajax.php", body = form))
            .awaitSuccess()
            .bodyString()
            .substringAfter(":\"")
            .substringBefore('"')
            .b64Decode()
            .let(Jsoup::parse)

        val url = doc.selectFirst("iframe")!!.attr("src")

        return Pair(quality, url)
    }

    private val filelionsExtractor by lazy { StreamWishExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }

    private suspend fun getVideosFromEmbed(quality: String, link: String): List<Video> = when {
        "filelions" in link -> {
            filelionsExtractor.videosFromUrl(link, videoNameGen = { "FileLions - $it" })
        }

        "yourupload" in link -> {
            val id = link.substringAfter("id=").substringBefore("&")
            val url = "https://yourupload.com/embed/$id"
            yourUploadExtractor.videoFromUrl(url, headers, "YourUpload - $quality")
        }

        "desustream" in link -> {
            client.newCall(GET(link, headers)).awaitSuccess().let {
                val doc = it.useAsJsoup()
                val script = doc.selectFirst("script:containsData(sources)")!!.data()
                val videoUrl = script.substringAfter("sources:[{")
                    .substringAfter("file':'")
                    .substringBefore("'")
                listOf(Video(videoUrl = videoUrl, videoTitle = "DesuStream - $quality", headers = headers))
            }
        }

        "mp4upload" in link -> {
            client.newCall(GET(link, headers)).awaitSuccess().let {
                val doc = it.useAsJsoup()
                val script = doc.selectFirst("script:containsData(player.src)")!!.data()
                val videoUrl = script.substringAfter("src: \"").substringBefore('"')
                listOf(Video(videoUrl = videoUrl, videoTitle = "Mp4upload - $quality", headers = headers))
            }
        }

        "vidhide" in link -> {
            vidHideExtractor.videosFromUrl(link)
        }

        else -> emptyList()
    }

    private fun getNonce(action: String): String {
        val form = FormBody.Builder().add("action", action).build()
        return client.newCall(POST("$baseUrl/wp-admin/admin-ajax.php", body = form))
            .execute()
            .bodyString()
            .substringAfter(":\"")
            .substringBefore('"')
    }

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Genres",
            arrayOf(
                Pair("<select>", ""),
                Pair("Action", "action"),
                Pair("Adventure", "adventure"),
                Pair("Comedy", "comedy"),
                Pair("Demons", "demons"),
                Pair("Drama", "drama"),
                Pair("Ecchi", "ecchi"),
                Pair("Fantasy", "fantasy"),
                Pair("Game", "game"),
                Pair("Harem", "harem"),
                Pair("Historical", "historical"),
                Pair("Horror", "horror"),
                Pair("Josei", "josei"),
                Pair("Magic", "magic"),
                Pair("Martial Arts", "martial-arts"),
                Pair("Mecha", "mecha"),
                Pair("Military", "military"),
                Pair("Music", "music"),
                Pair("Mystery", "mystery"),
                Pair("Psychological", "psychological"),
                Pair("Parody", "parody"),
                Pair("Police", "police"),
                Pair("Romance", "romance"),
                Pair("Samurai", "samurai"),
                Pair("School", "school"),
                Pair("Sci-Fi", "sci-fi"),
                Pair("Seinen", "seinen"),
                Pair("Shoujo", "shoujo"),
                Pair("Shoujo Ai", "shoujo-ai"),
                Pair("Shounen", "shounen"),
                Pair("Slice of Life", "slice-of-life"),
                Pair("Sports", "sports"),
                Pair("Space", "space"),
                Pair("Super Power", "super-power"),
                Pair("Supernatural", "supernatural"),
                Pair("Thriller", "thriller"),
                Pair("Vampire", "vampire"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    // ============================= Utilities ==============================
    private fun Element.getInfo(info: String, cut: Boolean = true): String? = selectFirst("p > span:has(b:contains($info))")?.text()
        ?.let {
            when {
                cut -> it.substringAfter(":")
                else -> it
            }.trim()
        }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending { it.videoTitle.contains(quality) },
        )
    }

    private fun String.b64Decode(): String = String(Base64.decode(this, Base64.DEFAULT))

    companion object {
        private const val EPISODE_LIST_SELECTOR = "#venkonten > div.venser > div:nth-child(8) > ul > li"
        private const val LATEST_SELECTOR = "div.detpost div.thumb > a"
        private const val LATEST_NEXT_PAGE_SELECTOR = "a.next.page-numbers"
        private const val VIDEO_LIST_SELECTOR = "div.mirrorstream ul li > a"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("d MMM,yyyy", Locale("id", "ID"))
        }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
