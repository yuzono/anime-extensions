package eu.kanade.tachiyomi.animeextension.de.kinoking

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import keiyoushi.annotation.Source
import org.jsoup.nodes.Element

@Source
abstract class Kinoking : DooPlay() {
    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_TITLE = "Standard-Hoster"
        private const val PREF_HOSTER_DEFAULT = "https://dood"
        private val PREF_HOSTER_ENTRIES = arrayOf("Doodstream", "Voe", "Filehosted")
        private val PREF_HOSTER_VALUES = arrayOf("https://dood", "https://voe.sx", "https://fs1.filehosted")

        private const val PREF_HOSTER_SELECTION_KEY = "hoster_selection"
        private const val PREF_HOSTER_SELECTION_TITLE = "Hoster auswählen"
        private val PREF_HOSTER_SELECTION_ENTRIES = PREF_HOSTER_ENTRIES
        private val PREF_HOSTER_SELECTION_VALUES = arrayOf("dood", "voe", "filehosted")
        private val PREF_HOSTER_SELECTION_DEFAULT = PREF_HOSTER_SELECTION_VALUES.toSet()
    }

    override val videoSortPrefKey = PREF_HOSTER_KEY
    override val videoSortPrefDefault = PREF_HOSTER_DEFAULT

    // ============================== Popular ===============================
    override fun popularAnimeSelector(): String = "div#featured-titles div.poster"

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector(): String = "#nextpagination"

    // ============================== Episodes ==============================
    // Little workaround to show season episode names like the original extension
    // TODO: Create a "getEpisodeName(element, seasonName)" function in DooPlay class
    override fun episodeFromElement(element: Element, seasonName: String) = super.episodeFromElement(element, seasonName).apply {
        val substring = name.substringBefore(" -")
        val newString = substring.replace("Season", "Staffel")
            .replace("x", "Folge")
        name = name.replace("$substring -", "$newString :")
    }

    // ============================ Video Links =============================
    override suspend fun playerVideoList(player: Element, name: String, pageUrl: String): List<Video> {
        val link = getPlayerUrl(player) ?: return emptyList()
        val hosterSelection = preferences.getStringSet(PREF_HOSTER_SELECTION_KEY, PREF_HOSTER_SELECTION_DEFAULT)!!
        return getPlayerVideos(link, hosterSelection)
    }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    private suspend fun getPlayerVideos(link: String, hosterSelection: Set<String>): List<Video> = when {
        link.contains("https://dood") && hosterSelection.contains("dood") -> {
            val quality = "Doodstream"
            val redirect = !link.contains("https://doodstream")
            doodExtractor.videosFromUrl(link, quality, redirect)
        }

        link.contains("https://voe.sx") && hosterSelection.contains("voe") -> {
            voeExtractor.videosFromUrl(link)
        }

        link.contains("filehosted") && hosterSelection.contains("filehosted") -> {
            listOf(Video(videoUrl = link, videoTitle = "Filehosted"))
        }

        else -> null
    }.orEmpty()

    // ============================== Settings ==============================
    @Suppress("UNCHECKED_CAST")
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = PREF_HOSTER_TITLE
            entries = PREF_HOSTER_ENTRIES
            entryValues = PREF_HOSTER_VALUES
            setDefaultValue(PREF_HOSTER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_HOSTER_SELECTION_KEY
            title = PREF_HOSTER_SELECTION_TITLE
            entries = PREF_HOSTER_SELECTION_ENTRIES
            entryValues = PREF_HOSTER_SELECTION_VALUES
            setDefaultValue(PREF_HOSTER_SELECTION_DEFAULT)

            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }.also(screen::addPreference)
    }
}
