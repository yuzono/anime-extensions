package eu.kanade.tachiyomi.animeextension.pt.animesonlinecc

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class AnimesOnlineCC : DooPlay() {

    // ============================== Popular ===============================
    override fun popularAnimeSelector() = "article.w_item_b > a"
    override fun popularAnimeUrl(page: Int) = latestUpdatesUrl(page)

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector() = "div.pagination > a.arrow_pag > i.icon-caret-right"

    // =============================== Search ===============================
    override fun searchAnimeSelector() = "div#animation-2 > article > div.poster > a"
    override fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    // =============================== Episode ===============================
    override fun episodeFromElement(element: Element, seasonName: String): SEpisode = SEpisode.create().apply {
        val epNum = element.selectFirst("div.numerando")!!.text()
            .let(episodeNumberRegex::find)
            ?.groupValues
            ?.last() ?: "0"
        val href = element.selectFirst("a[href]")!!
        val episodeName = href.ownText()
        episode_number = epNum.toFloatOrNull() ?: 0F
        date_upload = element.selectFirst(episodeDateSelector)
            ?.text()
            ?.toDate() ?: 0L
        name = "$episodeSeasonPrefix $seasonName x $epNum - $episodeName"
        scanlator = "$episodeSeasonPrefix $seasonName"
        setUrlWithoutDomain(href.attr("href"))
    }

    // =========================== Anime Details ============================
    override val additionalInfoSelector = "div.wp-content"

    override fun animeDetailsParse(document: Document): SAnime {
        val sheader = document.selectFirst("div.sheader")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            sheader.selectFirst("div.poster > img")!!.let {
                thumbnail_url = it.getImageUrl()
                title = it.attr("alt").ifEmpty {
                    sheader.selectFirst("div.data > h1")!!.text()
                }
            }

            genre = sheader.select("div.data div.sgeneros > a")
                .eachText()
                .joinToString()

            description = document.getDescription()
        }
    }

    // ============================ Video Links =============================
    override val playerOptionSelector = "#playex iframe"

    override fun playerName(player: Element): String {
        val id = player.parent()!!.attr("id")
        return player.ownerDocument()!!
            .selectFirst("a.options[href=\"#$id\"]")
            ?.text()
            ?.trim()
            .orEmpty()
    }

    override val prefQualityValues = arrayOf("360p", "720p")
    override val prefQualityEntries = prefQualityValues

    private val bloggerExtractor by lazy { BloggerExtractor(client) }

    override suspend fun hosterListParse(document: Document): List<Hoster> = document.select(playerOptionSelector).flatMapIndexed { index, player ->
            runCatching {
                playerVideoList(player, playerName(player).ifEmpty { "Player ${index + 1}" }, document.location())
            }.getOrElse { if (it is CancellationException) throw it else emptyList() }
    }.toHosterList()

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = player.attr("src")
        val language = name.takeIf { it.equals("legendado", true) || it.equals("dublado", true) }.orEmpty()

        return when {
            "blogger.com" in url -> bloggerExtractor.videosFromUrl(url, headers, language)
            else -> emptyList()
        }
    }

    // ============================== Filters ===============================
    override fun genresListUrl() = "$baseUrl/generos/"
    override fun genresListSelector() = ".wp-content a"

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoLanguagePref = ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = PREF_LANGUAGE_TITLE
            entries = PREF_LANGUAGE_ENTRIES
            entryValues = PREF_LANGUAGE_VALUES
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }

        screen.addPreference(videoLanguagePref)
        super.setupPreferenceScreen(screen)
    }

    // ============================= Utilities ==============================
    override val animeMenuSelector = "div.pag_episodes div.item a[href] i.icon-bars"

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return sortedByDescending { it.hosterName.equals(language, true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault)!!
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.lowercase().contains(language.lowercase()) },
                { it.videoTitle.lowercase().contains(quality.lowercase()) },
                { REGEX_QUALITY.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed().preferFirst {
            it.videoTitle.lowercase().let { title -> language.lowercase() in title && quality.lowercase() in title }
        }
    }

    companion object {
        private val REGEX_QUALITY by lazy { Regex("""(\d+)p""") }

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "Legendado"
        private const val PREF_LANGUAGE_TITLE = "Língua preferida"
        private val PREF_LANGUAGE_VALUES = arrayOf("Legendado", "Dublado")
        private val PREF_LANGUAGE_ENTRIES = PREF_LANGUAGE_VALUES
    }
}
