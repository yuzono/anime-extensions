package eu.kanade.tachiyomi.animeextension.all.debridindex

import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animeextension.all.debridindex.dto.RootFiles
import eu.kanade.tachiyomi.animeextension.all.debridindex.dto.SubFiles
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class DebridIndex :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val tokenKey = requireToken()
        val debridProvider = debridProvider().lowercase()
        return client.get("$baseUrl/$debridProvider=$tokenKey/catalog/other/torrentio-$debridProvider.json", CacheControl.FORCE_NETWORK)
            .parseAs<RootFiles>()
            .toAnimesPage()
    }

    private fun RootFiles.toAnimesPage(): AnimesPage {
        val animeList = metas?.map { meta ->
            SAnime.create().apply {
                title = meta.name
                url = meta.id
                thumbnail_url = if (meta.name == "Downloads") {
                    "https://i.ibb.co/MGmhmJg/download.png"
                } else {
                    "https://i.ibb.co/Q9GPtbC/default.png"
                }
            }
        } ?: emptyList()
        return AnimesPage(animeList, false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$id", filters)
        }
        val searchQuery = query.removePrefix(PREFIX_SEARCH)

        val tokenKey = requireToken()
        val debridProvider = debridProvider()
        // Debrid Search answers 400 Bad request for Premiumize
        if (debridProvider == "Premiumize") throw Exception("Search isn't available for Premiumize.")
        // Used Debrid Search v0.1.8 https://68d69db7dc40-debrid-search.baby-beamup.club/configure
        val url = "https://68d69db7dc40-debrid-search.baby-beamup.club/%7B%22DebridProvider%22%3A%22$debridProvider%22%2C%22DebridApiKey%22%3A%22$tokenKey%22%7D/catalog/other/debridsearch/"
            .toHttpUrl().newBuilder()
            .addPathSegment("search=$searchQuery.json")
            .build()
        return client.get(url, CacheControl.FORCE_NETWORK)
            .parseAs<RootFiles>()
            .toAnimesPage()
    }

    // ============================== Details ===============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // ============================== Episodes ==============================
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val tokenKey = requireToken()
        val debridProvider = debridProvider().lowercase()
        val files = client.get("$baseUrl/$debridProvider=$tokenKey/meta/other/${anime.url}.json", CacheControl.FORCE_NETWORK)
            .parseAs<SubFiles>()
        return files.meta?.videos?.mapIndexed { index, video ->
            SEpisode.create().apply {
                episode_number = (index + 1).toFloat()
                name = if (preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)) {
                    video.title.trim().split('/').last()
                } else {
                    video.title.trim()
                        .replace("[", "(")
                        .replace("]", ")")
                        .replace("/", "\uD83D\uDCC2 ")
                }
                url = video.streams.firstOrNull()?.url.orEmpty()
                date_upload = DATE_FORMATTER.tryParse(video.released)
            }
        }?.reversed() ?: emptyList()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // Episodes whose file had no stream were stored with an empty url
        if (episode.url.isEmpty()) return emptyList()
        return listOf(Video(videoUrl = episode.url, videoTitle = episode.name.split("/").last())).toHosterList()
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    // ============================= Utilities ==============================
    // The preference screen stores PREF_TOKEN_DEFAULT until a token is entered
    private fun requireToken(): String = preferences.getString(PREF_TOKEN_KEY, null)
        ?.takeUnless { it.isBlank() || it == PREF_TOKEN_DEFAULT }
        ?: throw Exception("Please enter the token in extension settings.")

    // Older versions stored the default as "realdebrid"
    private fun debridProvider(): String {
        val stored = preferences.getString(PREF_DEBRID_KEY, null)
        return PREF_DEBRID_VALUES.firstOrNull { it.equals(stored, ignoreCase = true) } ?: PREF_DEBRID_DEFAULT
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // Debrid provider
        ListPreference(screen.context).apply {
            key = PREF_DEBRID_KEY
            title = "Debird Provider"
            entries = PREF_DEBRID_ENTRIES
            entryValues = PREF_DEBRID_VALUES
            setDefaultValue(PREF_DEBRID_DEFAULT)
            summary = "Don't forget to enter your token key."

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        // Token
        EditTextPreference(screen.context).apply {
            key = PREF_TOKEN_KEY
            title = "Real Debrid Token"
            setDefaultValue(PREF_TOKEN_DEFAULT)
            summary = PREF_TOKEN_SUMMARY

            setOnPreferenceChangeListener { _, newValue ->
                runCatching {
                    val value = (newValue as String).trim().ifBlank { PREF_TOKEN_DEFAULT }
                    Toast.makeText(screen.context, "Restart app to apply new setting.", Toast.LENGTH_LONG).show()
                    preferences.edit().putString(key, value).commit()
                }.getOrDefault(false)
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = IS_FILENAME_KEY
            title = "Only display filename"
            setDefaultValue(IS_FILENAME_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
            summary = "Will note display full path of episode."
        }.also(screen::addPreference)
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        // Token
        private const val PREF_TOKEN_KEY = "token"
        private const val PREF_TOKEN_DEFAULT = "none"
        private const val PREF_TOKEN_SUMMARY = "For temporary uses. Updating the extension will erase this setting."

        // Debird
        private const val PREF_DEBRID_KEY = "debrid_provider"
        private const val PREF_DEBRID_DEFAULT = "RealDebrid"
        private val PREF_DEBRID_ENTRIES = arrayOf(
            "RealDebrid",
            "Premiumize",
            "AllDebrid",
            "DebridLink",
        )
        private val PREF_DEBRID_VALUES = arrayOf(
            "RealDebrid",
            "Premiumize",
            "AllDebrid",
            "DebridLink",
        )

        private const val IS_FILENAME_KEY = "filename"
        private const val IS_FILENAME_DEFAULT = false

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }
    }
}
