package eu.kanade.tachiyomi.animeextension.id.kuronime

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.id.kuronime.extractors.AnimekuExtractor
import eu.kanade.tachiyomi.animeextension.id.kuronime.extractors.HxFileExtractor
import eu.kanade.tachiyomi.animeextension.id.kuronime.extractors.LinkBoxExtractor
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
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class Kuronime :
    AniSource(),
    ConfigurableAnimeSource {
    override val supportsLatest: Boolean = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ==============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(popularAnimeSelector(), popularAnimeNextPageSelector(), ::popularAnimeFromElement)
    }

    private fun popularRequest(page: Int): Request = GET("$baseUrl/anime/page/$page")

    private fun popularAnimeSelector(): String = "div.listupd > article"

    private fun popularAnimeFromElement(element: Element): SAnime = getAnimeFromAnimeElement(element)

    private fun popularAnimeNextPageSelector(): String = "div.pagination > a.next"

    // =============================== Latest ==============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)
    }

    private fun latestRequest(page: Int): Request = GET("$baseUrl/anime/?page=$page&status=ongoing&sub=&order=update")

    private fun latestUpdatesSelector(): String = "div.listupd > article"

    private fun latestUpdatesFromElement(element: Element): SAnime = getAnimeFromAnimeElement(element)

    private fun latestUpdatesNextPageSelector(): String = "div.pagination > a.next"

    // =============================== Search ==============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use { response ->
        response.asJsoup().toAnimesPage(searchAnimeSelector(), searchAnimeNextPageSelector(), ::searchAnimeFromElement)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // filter and stuff in v2
        return GET("$baseUrl/page/$page/?s=$query")
    }

    private fun searchAnimeSelector(): String = "div.listupd > article"

    private fun searchAnimeFromElement(element: Element): SAnime = getAnimeFromAnimeElement(element)

    private fun searchAnimeNextPageSelector(): String = "a.next.page-numbers"

    private fun Document.toAnimesPage(selector: String, next: String?, from: (Element) -> SAnime) = AnimesPage(select(selector).map(from), next?.let { selectFirst(it) } != null)

    private fun getAnimeFromAnimeElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.selectFirst("div > a")!!.attr("href"))

        val thumbnailElement = element.selectFirst("div > a > div.limit > img")!!
        val thumbnail = thumbnailElement.attr("src")
        anime.thumbnail_url = if (thumbnail.startsWith("https:")) {
            thumbnail
        } else {
            if (thumbnailElement.hasAttr("data-src")) thumbnailElement.attr("data-src") else ""
        }
        anime.title = element.select("div > a > div.tt > h4").text()
        return anime
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) document.select(episodeListSelector()).map(::episodeFromElement) else episodes,
            )
        }
    }

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val infodetail = document.select("div.infodetail")
        val status = parseStatus(infodetail.select("ul > li:nth-child(3)").text().replace("Status: ", ""))
        anime.title = infodetail.select("ul > li:nth-child(1)").text().replace("Judul: ", "")
        anime.genre = infodetail.select("ul > li:nth-child(2)").joinToString(", ") { it.text() }
        anime.status = status
        anime.artist = infodetail.select("ul > li:nth-child(4)").text().replace("Studio: ", "")
        anime.author = "UNKNOWN"
        anime.description = "Synopsis: \n" + document.select("div.main-info > div.con > div.r > div > span > p").text()
        return anime
    }

    private fun parseStatus(statusString: String): Int = when (statusString.lowercase(Locale.US)) {
        "ongoing" -> SAnime.ONGOING
        "completed" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    private fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        val epsNum = getNumberFromEpsString(element.select("span.lchx").text())
        episode.setUrlWithoutDomain(element.selectFirst("a")!!.attr("href"))
        episode.episode_number = when {
            epsNum.isNotEmpty() -> epsNum.toFloatOrNull() ?: 1F
            else -> 1F
        }
        episode.name = element.select("span.lchx").text()

        return episode
    }

    private fun getNumberFromEpsString(epsStr: String): String = epsStr.filter { it.isDigit() }

    private fun episodeListSelector(): String = "div.bixbox.bxcl > ul > li"

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val videoList = mutableListOf<Video>()

        val hosterSelection = preferences.getStringSet(
            "hoster_selection",
            setOf("animeku", "mp4upload", "yourupload", "streamlare", "linkbox"),
        )!!

        document.select("select.mirror > option[value]").forEach { opt ->
            val decoded = if (opt.attr("value").isEmpty()) {
                document.selectFirst("iframe")!!.attr("data-src")
            } else {
                Jsoup.parse(
                    String(Base64.decode(opt.attr("value"), Base64.DEFAULT)),
                ).select("iframe[data-src~=.]").attr("data-src")
            }

            when {
                hosterSelection.contains("animeku") && decoded.contains("animeku.org") -> {
                    videoList.addAll(AnimekuExtractor(client).getVideosFromUrl(decoded, opt.text()))
                }

                hosterSelection.contains("mp4upload") && decoded.contains("mp4upload.com") -> {
                    val videos = Mp4uploadExtractor(client).videosFromUrl(decoded, headers, suffix = " - ${opt.text()}")
                    videoList.addAll(videos)
                }

                hosterSelection.contains("yourupload") && decoded.contains("yourupload.com") -> {
                    videoList.addAll(YourUploadExtractor(client).videoFromUrl(decoded, headers, opt.text(), "Original - "))
                }

                hosterSelection.contains("streamlare") && decoded.contains("streamlare.com") -> {
                    videoList.addAll(StreamlareExtractor(client).videosFromUrl(decoded, suffix = "- " + opt.text()))
                }

                hosterSelection.contains("hxfile") && decoded.contains("hxfile.co") -> {
                    videoList.addAll(HxFileExtractor(client).getVideoFromUrl(decoded, opt.text()))
                }

                hosterSelection.contains("linkbox") && decoded.contains("linkbox.to") -> {
                    videoList.addAll(LinkBoxExtractor(client).videosFromUrl(decoded, opt.text()))
                }
            }
        }

        return videoList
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

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val hostSelection = MultiSelectListPreference(screen.context).apply {
            key = "hoster_selection"
            title = "Enable/Disable Hosts"
            entries = arrayOf("Animeku", "Mp4Upload", "YourUpload", "Streamlare", "Hxfile", "Linkbox")
            entryValues = arrayOf("animeku", "mp4upload", "yourupload", "streamlare", "hxfile", "linkbox")
            setDefaultValue(setOf("animeku", "mp4upload", "yourupload", "streamlare", "linkbox"))

            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p", "HD", "SD")
            entryValues = arrayOf("1080", "720", "480", "360", "HD", "SD")
            setDefaultValue("1080")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(hostSelection)
        screen.addPreference(videoQualityPref)
    }
}
