package eu.kanade.tachiyomi.animeextension.en.pinoymoviepedia

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import org.jsoup.nodes.Element
import java.net.URLEncoder

@Source
abstract class PinoyMoviePedia : DooPlay() {
    override val supportsLatest = false

    // ============================== Popular ===============================
    override fun popularAnimeUrl(page: Int) = "$baseUrl/ratings/page/$page"

    override fun popularAnimeSelector() = latestUpdatesSelector()

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    override fun latestUpdatesUrl(page: Int) = "$baseUrl/ano/2024/page/$page"

    override val episodeMovieText = "Movie"

    override val episodeSeasonPrefix = "Season"
    override val prefQualityTitle = "Preferred quality"

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val mixDropExtractor by lazy { MixDropExtractor(client) }

    // ============================ Video Links =============================
    override val playerOptionSelector = "ul#playeroptionsul li"

    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val url = getPlayerUrl(player) ?: return emptyList()
        return extractVideos(url, name)
    }

    private fun extractVideos(url: String, lang: String): List<Video> = when {
        "dood" in url -> doodExtractor.videosFromUrl(url, lang)
        "mixdrop" in url -> mixDropExtractor.videosFromUrl(url, lang)
        else -> null
    } ?: emptyList()

    // ============================== Filters ===============================
    override val fetchGenres = false

    override fun getFilterList() = PinoyMoviePediaFilters.FILTER_LIST

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val params = PinoyMoviePediaFilters.getSearchParameters(filters)
        val path = when {
            params.genre.isNotBlank() -> {
                if (params.genre in listOf("ratings")) {
                    "/${params.genre}"
                } else {
                    "/genre/${params.genre}"
                }
            }

            else -> buildString {
                append(
                    when {
                        query.isNotBlank() -> "/?s=${URLEncoder.encode(query, "UTF-8")}"
                        else -> "/"
                    },
                )
            }
        }

        return if (path.startsWith("/?s=")) {
            "$baseUrl/page/$page$path"
        } else {
            "$baseUrl$path/page/$page"
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen) // Quality preference

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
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
    override fun String.toDate() = 0L

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(server, true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(prefQualityKey, prefQualityDefault)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
            ),
        ).reversed().preferFirst { it.videoTitle.contains(server, true) && it.videoTitle.contains(quality) }
    }

    override val prefQualityValues = arrayOf("480p", "720p", "1080p")
    override val prefQualityEntries = prefQualityValues

    companion object {
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "DoodStream"
        private val SERVER_LIST = arrayOf("DoodStream", "MixDrop")
    }
}
