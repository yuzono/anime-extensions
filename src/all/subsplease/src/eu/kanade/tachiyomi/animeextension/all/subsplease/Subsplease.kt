package eu.kanade.tachiyomi.animeextension.all.subsplease

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Subsplease :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private fun apiUrl(function: String, vararg params: Pair<String, String>): HttpUrl = "$baseUrl/api/".toHttpUrl().newBuilder()
        .addQueryParameter("f", function)
        .addQueryParameter("tz", TIME_ZONE)
        .apply { params.forEach { (name, value) -> addQueryParameter(name, value) } }
        .build()

    // Popular

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val schedule = client.get(apiUrl("schedule")).parseAs<ScheduleDto>().schedule
        val animeList = schedule.values.flatten().map { item ->
            SAnime.create().apply {
                title = item.title
                url = "/shows/${item.page}"
                thumbnail_url = item.imageUrl.toThumbnailUrl()
            }
        }
        return AnimesPage(animeList, hasNextPage = false)
    }

    // Latest

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        // Page 2+ use the 'p' parameter with (page number - 1)
        val url = if (page == 1) apiUrl("latest") else apiUrl("latest", "p" to "${page - 1}")
        val latestHeaders = headersBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", "$baseUrl/")
            .build()

        val animeList = client.get(url, latestHeaders).parseAs<JsonElement>().toReleases()
            .distinctBy { it.page }
            .mapNotNull { it.toSAnime() }

        // Stop at page 2 to prevent requesting page 3, which returns "error: limit reached"
        return AnimesPage(animeList, hasNextPage = page < 2)
    }

    // Search

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // One entry per release: keep each show once
        val animeList = client.get(apiUrl("search", "s" to query)).parseAs<JsonElement>().toReleases()
            .distinctBy { it.page }
            .mapNotNull { it.toSAnime() }
        return AnimesPage(animeList, hasNextPage = false)
    }

    private fun ReleaseDto.toSAnime(): SAnime? {
        val page = page ?: return null
        return SAnime.create().apply {
            title = show
            url = "/shows/$page"
            thumbnail_url = imageUrl.toThumbnailUrl()
        }
    }

    private fun String?.toThumbnailUrl(): String? = this?.takeIf { it.isNotBlank() }?.let { "$baseUrl$it" }

    // The API returns [] instead of {} when there are no releases
    private fun JsonElement?.toReleases(): List<ReleaseDto> = (this as? JsonObject)?.values?.map { it.parseAs<ReleaseDto>() }.orEmpty()

    // Details and episodes

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get("$baseUrl${anime.url}", CacheControl.FORCE_NETWORK).asJsoup()
        // Episodes first: a failed episode fetch must not leave the anime half-updated
        val newEpisodes = if (fetchEpisodes) fetchEpisodes(document) else episodes
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document, anime) else anime,
            episodes = newEpisodes,
        )
    }

    private fun animeDetailsParse(document: Document, anime: SAnime): SAnime = anime.apply {
        description = document.select("div.series-syn p ").text()
    }

    private suspend fun fetchEpisodes(document: Document): List<SEpisode> {
        val sId = document.select("#show-release-table").attr("sid")
        val showUrl = apiUrl("show", "sid" to sId)
        // Kept as is: the stored url is the show API url with the episode number appended
        val episodeUrlPrefix = "/api/?f=show&tz=$TIME_ZONE&sid=$sId"

        val releases = client.get(showUrl, CacheControl.FORCE_NETWORK).parseAs<JsonElement>()
            .let { (it as? JsonObject)?.get("episode") }
            .toReleases()

        val episodeList = mutableListOf<SEpisode>()
        releases.forEach { release ->
            val num = release.episode
            episodeList += SEpisode.create().apply {
                episode_number = num.takeWhile { it.isDigit() || it == '.' }.toFloatOrNull()
                    ?: episodeList.lastOrNull()?.let { it.episode_number - 0.5F }
                    ?: 0F
                name = "Episode $num"
                date_upload = dateTimeFormat.tryParse(release.releaseDate?.trim())
                url = "$episodeUrlPrefix&num=$num"
            }
        }
        return episodeList
    }

    private val dateTimeFormat by lazy { SimpleDateFormat("E, dd MMM yyyy HH:mm:ss Z", Locale.ENGLISH) }

    // Videos

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = "$baseUrl${episode.url}".toHttpUrl()
        // The stored url keeps num raw: queryParameter would decode a '+' into a space
        val num = episode.url.substringAfter("&num=")
        val debridProvider = preferences.debridProvider

        val releases = client.get(url, CacheControl.FORCE_NETWORK).parseAs<JsonElement>()
            .let { (it as? JsonObject)?.get("episode") }
            .toReleases()

        return releases.filter { it.episode == num }
            .flatMap { it.downloads }
            .map { download ->
                val quality = "${download.res}p"
                val videoUrl = when (debridProvider) {
                    PREF_DEBRID_DEFAULT -> download.magnet
                    else -> debrid(download.magnet, debridProvider)
                }
                Video(videoUrl = videoUrl, videoTitle = quality)
            }
            .toHosterList()
    }

    private fun debrid(magnet: String, debridProvider: String): String {
        var infohash = ""
        var title = ""
        MAGNET_REGEX.findAll(magnet).forEach { match ->
            match.groups[1]?.value?.let { infohash = it }
            match.groups[2]?.value?.let { title = it }
        }
        val token = preferences.token
        return "https://torrentio.strem.fun/resolve/$debridProvider/$token/$infohash/null/0/$title"
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.quality
        return this.sortedByDescending { it.videoTitle.contains(quality) }
    }

    // Preferences

    private var SharedPreferences.token by preferences.delegate(PREF_TOKEN_KEY, PREF_TOKEN_DEFAULT)

    private val SharedPreferences.debridProvider
        get() = getString(PREF_DEBRID_KEY, PREF_DEBRID_DEFAULT)!!

    private val SharedPreferences.quality
        get() = getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // quality
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Default-Quality",
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        // Debrid provider
        screen.addListPreference(
            key = PREF_DEBRID_KEY,
            title = "Debrid Provider",
            entries = PREF_DEBRID_ENTRIES,
            entryValues = PREF_DEBRID_VALUES,
            default = PREF_DEBRID_DEFAULT,
            summary = "%s",
        )

        // Token
        screen.addEditTextPreference(
            key = PREF_TOKEN_KEY,
            title = "Token",
            default = PREF_TOKEN_DEFAULT,
            summary = PREF_TOKEN_SUMMARY,
        ) { newValue ->
            val value = newValue.trim().ifBlank { PREF_TOKEN_DEFAULT }
            preferences.token = value
        }
    }

    companion object {
        private const val TIME_ZONE = "Europe/Berlin"

        private val MAGNET_REGEX = Regex("xt=urn:btih:([A-Fa-f0-9]{40}|[A-Za-z0-9]{32})|dn=([^&]+)")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p")
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480")
        private val PREF_QUALITY_DEFAULT = PREF_QUALITY_VALUES.first()

        // Token
        private const val PREF_TOKEN_KEY = "token"
        private const val PREF_TOKEN_DEFAULT = ""
        private const val PREF_TOKEN_SUMMARY = "Debrid API Token"

        // Debrid
        private const val PREF_DEBRID_KEY = "debrid_provider"
        private val PREF_DEBRID_ENTRIES = listOf(
            "None",
            "RealDebrid",
            "Premiumize",
            "AllDebrid",
            "DebridLink",
            "Offcloud",
            "TorBox",
        )
        private val PREF_DEBRID_VALUES = listOf(
            "none",
            "realdebrid",
            "premiumize",
            "alldebrid",
            "debridlink",
            "offcloud",
            "torbox",
        )
        private val PREF_DEBRID_DEFAULT = PREF_DEBRID_VALUES.first()
    }
}
