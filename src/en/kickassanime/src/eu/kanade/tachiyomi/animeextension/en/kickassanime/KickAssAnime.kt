package eu.kanade.tachiyomi.animeextension.en.kickassanime

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

@Source
abstract class KickAssAnime :
    AniSource(),
    ConfigurableAnimeSource {

    private val apiUrl: String
        get() = "$baseUrl/api/show"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val extractor by lazy { CatPlayerExtractor(client, headers) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = getShowList("trending", page)

    private suspend fun getShowList(path: String, page: Int): AnimesPage {
        val data = client.get("$apiUrl/$path?page=$page").parseAs<PopularResponseDto>()
        return AnimesPage(data.result.map { it.toSAnime() }, data.pageCount > page)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val data = client.get("$apiUrl/recent?type=all&page=$page").parseAs<RecentsResponseDto>()
        return AnimesPage(data.result.map { it.toSAnime() }, data.hadNext)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.let { url ->
            if (url.host != baseUrl.toHttpUrl().host && url.host !in OLD_HOSTS) throw Exception("Unsupported url")
            val slug = url.pathSegments.firstOrNull()?.takeIf(String::isNotEmpty) ?: throw Exception("Unsupported url")
            return getAnimeBySlug(slug)
        }
        if (query.startsWith(PREFIX_SEARCH)) return getAnimeBySlug(query.removePrefix(PREFIX_SEARCH))

        val params = Filters.getSearchParameters(filters)
        if (params.subPage.isNotEmpty()) {
            return when (params.subPage) {
                "show/recent" -> getLatestUpdates(page)
                "anime" -> getAnimeList(page, null)
                else -> getShowList(params.subPage.removePrefix("show/"), page)
            }
        }

        val encodedFilters = params.filters
            .takeUnless { it == "{}" }
            ?.let { Base64.encodeToString(it.encodeToByteArray(), Base64.NO_WRAP) }

        if (query.isBlank()) return getAnimeList(page, encodedFilters)

        val body = SearchRequestDto(page, query, encodedFilters).toJsonRequestBody()
        val data = client.post("$baseUrl/api/fsearch", body).parseAs<SearchResponseDto>()
        return AnimesPage(data.result.map { it.toSAnime() }, page < data.maxPage)
    }

    private suspend fun getAnimeList(page: Int, encodedFilters: String?): AnimesPage {
        val url = "$baseUrl/api/anime".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .apply { encodedFilters?.let { addQueryParameter("filters", it) } }
            .build()
        val data = client.get(url).parseAs<SearchResponseDto>()
        return AnimesPage(data.result.map { it.toSAnime() }, page < data.maxPage)
    }

    private suspend fun getAnimeBySlug(slug: String): AnimesPage {
        val anime = SAnime.create().apply { url = "/$slug" }
        return AnimesPage(listOf(fetchDetails(anime)), false)
    }

    override fun getFilterList(): AnimeFilterList = Filters.FILTER_LIST

    // =========================== Anime Details ============================
    override fun getAnimeUrl(anime: SAnime) = "$baseUrl${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val info = client.get(apiUrl + anime.url).parseAs<AnimeInfoDto>()
        val languages = getLanguages(anime)
        return SAnime.create().apply {
            url = anime.url
            title = preferredTitle(info.title, info.titleEn)
            thumbnail_url = info.poster?.let { "$baseUrl/${it.path}" }
            genre = info.genres.joinToString()
            status = info.status.parseStatus()
            description = buildString {
                info.synopsis?.takeIf(String::isNotBlank)?.let { append(it, "\n\n") }
                info.titleOriginal?.takeIf(String::isNotBlank)?.let { append("Original title: ", it, "\n") }
                info.type?.let { append("Type: ", it.uppercase(Locale.ROOT), "\n") }
                info.season?.let { append("Season: ", it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) }, "\n") }
                info.year?.let { append("Year: ", it.toString(), "\n") }
                if (languages.isNotEmpty()) append("Audio: ", languages.joinToString { it.languageName() })
            }.trim()
            initialized = true
        }
    }

    private suspend fun getLanguages(anime: SAnime): List<String> = client.get("$apiUrl${anime.url}/language").parseAs<LanguagesDto>().result

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val script = client.get(getAnimeUrl(anime)).asJsoup()
            .selectFirst("script:containsData(window.KAA)")?.data()
            ?: return emptyList()
        val related = kaaReturnRegex.find(script)?.groupValues?.get(1)
            ?.parseAs<KaaDto>(lenientJson)?.fetch?.detail?.related
            .orEmpty()
            .map { it.toSAnime() }
        return listOf(Related("Related", related))
    }

    // ============================== Episodes ==============================
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val prefLang = preferences.getString(PREF_AUDIO_LANG_KEY, PREF_AUDIO_LANG_DEFAULT)!!
        val pref2ndLang = preferences.getString(PREF_AUDIO_LANG_KEY_2ND, PREF_AUDIO_LANG_DEFAULT_2ND)!!
        val languages = getLanguages(anime).sortedWith(compareBy({ it != prefLang }, { it != pref2ndLang }))

        // Episode slugs differ per language: take every episode from the first language that has any
        for (lang in languages) {
            val firstPage = runCatching { getEpisodePage(anime, 1, lang) }.getOrNull()
            if (firstPage == null || firstPage.result.isEmpty()) continue

            val otherPages = (2..firstPage.pages.size).parallelCatchingMapNotNull { page ->
                getEpisodePage(anime, page, lang).result
            }.flatten()
            val languageName = lang.languageName()

            return (firstPage.result + otherPages).map { episode ->
                SEpisode.create().apply {
                    url = "${anime.url}/ep-${episode.episodeString}-${episode.slug}"
                    name = buildString {
                        append("Ep. ", episode.episodeString)
                        episode.title?.takeIf(String::isNotBlank)?.let { append(" - ", it) }
                    }
                    episode.episodeString.toFloatOrNull()?.let { episode_number = it }
                    scanlator = languageName
                }
            }.reversed()
        }
        return emptyList()
    }

    private suspend fun getEpisodePage(anime: SAnime, page: Int, lang: String) = client.get("$apiUrl${anime.url}/episodes?page=$page&lang=$lang")
        .parseAs<EpisodeResponseDto>()

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = apiUrl + episode.url.replace("/ep-", "/episode/ep-")
        val excluded = preferences.getStringSet(PREF_HOSTER_EXCLUDE_KEY, PREF_HOSTER_EXCLUDE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

        return client.get(url).parseAs<ServersDto>().servers
            .filterNot { it.name in excluded }
            .sortedByDescending { it.name == server }
            .mapIndexed { index, it ->
                // Load the preferred servers at once so the player has videos to start with
                Hoster(hosterUrl = it.src, hosterName = it.name, lazy = index >= EAGER_HOSTERS)
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = extractor.videosFromUrl(hoster.hosterUrl, hoster.hosterName)

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: qualityRegex.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
                .thenByDescending { it.bitrate ?: 0 },
        )
    }

    // ============================= Utilities ==============================
    private fun AnimeItemDto.toSAnime() = SAnime.create().apply {
        url = "/$slug"
        title = preferredTitle(this@toSAnime.title, titleEn)
        thumbnail_url = poster?.let { "$baseUrl/${it.path}" }
    }

    private fun preferredTitle(title: String, titleEn: String?): String {
        val useEnglish = preferences.getBoolean(PREF_USE_ENGLISH_KEY, PREF_USE_ENGLISH_DEFAULT)
        return titleEn?.takeIf { useEnglish && it.isNotBlank() } ?: title
    }

    private fun String.languageName(): String = LOCALE.firstOrNull { it.first == this }?.second
        ?: Locale.forLanguageTag(this).getDisplayName(Locale.ENGLISH).ifEmpty { this }

    private fun String?.parseStatus() = when (this) {
        "finished_airing" -> SAnime.COMPLETED
        "currently_airing" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    companion object {
        /** Old domains that redirect to the current one, still accepted in deeplinks. */
        private val OLD_HOSTS = setOf("kaa.lt", "kaa.to")

        private const val EAGER_HOSTERS = 2

        private val kaaReturnRegex = Regex("""return (\{.*\})\}\(""")
        private val qualityRegex = Regex("""(\d+)p""")
        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val SERVERS = arrayOf("VidStreaming", "CatStream", "BirdStream", "DuckStream")
        private val LOCALE = listOf(
            Pair("ja-JP", "Japanese"),
            Pair("en-US", "English"),
            Pair("es-ES", "Spanish (España)"),
            Pair("es-419", "Spanish (Latin America)"),
            Pair("ko-KR", "Korean"),
            Pair("zh-CN", "Chinese (Simplified)"),
        )

        const val PREFIX_SEARCH = "slug:"

        private const val PREF_USE_ENGLISH_KEY = "pref_use_english"
        private const val PREF_USE_ENGLISH_TITLE = "Use English titles"
        private const val PREF_USE_ENGLISH_SUMMARY = "Show Titles in English instead of Romanji when possible."
        private const val PREF_USE_ENGLISH_DEFAULT = false

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("240p", "360p", "480p", "720p", "1080p", "2160p")

        private const val PREF_AUDIO_LANG_KEY = "preferred_audio_lang"
        private const val PREF_AUDIO_LANG_TITLE = "Preferred audio language"
        private val PREF_AUDIO_LANG_DEFAULT = LOCALE[0].first

        private const val PREF_AUDIO_LANG_KEY_2ND = "preferred_audio_lang_2nd"
        private const val PREF_AUDIO_LANG_TITLE_2ND = "Secondary preferred audio language"
        private val PREF_AUDIO_LANG_DEFAULT_2ND = LOCALE[1].first

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_TITLE = "Preferred server"
        private val PREF_SERVER_DEFAULT = SERVERS[0]

        private const val PREF_HOSTER_EXCLUDE_KEY = "hoster_exclusion"
        private const val PREF_HOSTER_EXCLUDE_TITLE = "Excluded Hosts"
        private val PREF_HOSTER_EXCLUDE_DEFAULT = emptySet<String>()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_USE_ENGLISH_KEY
            title = PREF_USE_ENGLISH_TITLE
            summary = PREF_USE_ENGLISH_SUMMARY
            setDefaultValue(PREF_USE_ENGLISH_DEFAULT)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_LANG_KEY
            title = PREF_AUDIO_LANG_TITLE
            entries = LOCALE.map { it.second }.toTypedArray()
            entryValues = LOCALE.map { it.first }.toTypedArray()
            setDefaultValue(PREF_AUDIO_LANG_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_LANG_KEY_2ND
            title = PREF_AUDIO_LANG_TITLE_2ND
            entries = LOCALE.map { it.second }.toTypedArray()
            entryValues = LOCALE.map { it.first }.toTypedArray()
            setDefaultValue(PREF_AUDIO_LANG_DEFAULT_2ND)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = PREF_SERVER_TITLE
            entries = SERVERS
            entryValues = SERVERS
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_HOSTER_EXCLUDE_KEY
            title = PREF_HOSTER_EXCLUDE_TITLE
            entries = SERVERS
            entryValues = SERVERS
            setDefaultValue(PREF_HOSTER_EXCLUDE_DEFAULT)
            summary = "Choose which hosts you want to exclude"
        }.also(screen::addPreference)
    }
}
