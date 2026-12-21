package eu.kanade.tachiyomi.animeextension.en.kickassanime

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.AnimeInfoDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.EpisodeResponseDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.KaaDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.LanguagesDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.PopularItemDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.PopularResponseDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.RecentsResponseDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.SearchResponseDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.dto.ServersDto
import eu.kanade.tachiyomi.animeextension.en.kickassanime.extractors.KickAssAnimeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.util.Locale

@Source
abstract class KickAssAnime :
    AniSource(),
    ConfigurableAnimeSource {

    private val apiUrl: String
        get() = "$baseUrl/api/show"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val json: Json by injectLazy()

    // ============================== Popular ===============================
    private fun popularRequest(page: Int) = GET("$apiUrl/trending?page=$page")

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val data = response.parseAs<PopularResponseDto>()
        val animes = data.result.map(::popularAnimeFromObject)
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 0
        val hasNext = data.page_count > page
        return AnimesPage(animes, hasNext)
    }

    private fun popularAnimeFromObject(anime: PopularItemDto): SAnime = SAnime.create().apply {
        val useEnglish = preferences.getBoolean(PREF_USE_ENGLISH_KEY, PREF_USE_ENGLISH_DEFAULT)

        title = when {
            !anime.title_en.isNullOrBlank() && useEnglish -> anime.title_en
            else -> anime.title
        }.takeIf(String::isNotBlank)!!

        setUrlWithoutDomain("/${anime.slug}")
        thumbnail_url = "$baseUrl/${anime.poster.url}"
    }

    // ============================== Episodes ==============================
    private fun episodeRequest(anime: SAnime, page: Int, lang: String) = GET("$apiUrl${anime.url}/episodes?page=$page&lang=$lang")

    private suspend fun getEpisodeResponse(anime: SAnime, page: Int, lang: String): EpisodeResponseDto = client.newCall(episodeRequest(anime, page, lang))
        .awaitSuccess()
        .parseAs()

    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> {
        // Fetch what languages are available for this anime
        val languages = client.newCall(
            GET("$apiUrl${anime.url}/language"),
        ).awaitSuccess().parseAs<LanguagesDto>().result

        val prefLang = preferences.getString(PREF_AUDIO_LANG_KEY, PREF_AUDIO_LANG_DEFAULT)!!
        val pref2ndLang = preferences.getString(PREF_AUDIO_LANG_KEY_2ND, PREF_AUDIO_LANG_DEFAULT_2ND)!!

        val langOrder = languages
            .sortedWith(
                compareBy(
                    { it != prefLang },
                    { it != pref2ndLang },
                ),
            )

        val foundEpisodes = mutableListOf<SEpisode>()

        // Try preferred language first, then others
        for (lang in langOrder) {
            val firstPage = runCatching {
                getEpisodeResponse(anime, 1, lang)
            }.getOrNull()
            if (firstPage == null || firstPage.result.isEmpty()) continue

            val size = firstPage.pages.drop(1).size
            val otherPagesResults = (1..size).parallelCatchingMapNotNull { idx ->
                getEpisodeResponse(anime, idx + 1, lang).result
            }.flatten()

            (firstPage.result + otherPagesResults).map {
                SEpisode.create().apply {
                    name = "Ep. ${it.episode_string}" + if (!it.title.isNullOrBlank()) " - ${it.title}" else ""
                    url = "${anime.url}/ep-${it.episode_string}-${it.slug}"
                    it.episode_string.toFloatOrNull()?.let { eps ->
                        episode_number = eps
                    }
                    scanlator = lang.getLocale()
                }
            }.reversed()
                .let(foundEpisodes::addAll)

            // Already have episodes, no need to try other lang
            break
        }

        return foundEpisodes
    }

    // ============================ Video Links =============================
    private fun videoRequest(episode: SEpisode): Request {
        val url = apiUrl + episode.url.replace("/ep-", "/episode/ep-")
        return GET(url)
    }

    private val kickAssAnimeExtractor by lazy { KickAssAnimeExtractor(client, json, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videoParse).toHosterList()

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    private fun videoParse(response: Response): List<Video> {
        val videos = response.parseAs<ServersDto>()
        val hosterExclusion = preferences.getStringSet(PREF_HOSTER_EXCLUDE_KEY, PREF_HOSTER_EXCLUDE_DEFAULT)!!

        return videos.servers.parallelCatchingFlatMapBlocking {
            if (hosterExclusion.contains(it.name)) return@parallelCatchingFlatMapBlocking emptyList()
            kickAssAnimeExtractor.videosFromUrl(it.src, it.name)
        }
    }

    // =========================== Anime Details ============================
    override fun getAnimeUrl(anime: SAnime) = "$baseUrl${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) client.newCall(detailsRequest(anime)).awaitSuccess().use(::detailsParse).apply { url = anime.url } else anime,
        episodes = if (fetchEpisodes) fetchEpisodeList(anime) else episodes,
    )

    private fun detailsRequest(anime: SAnime) = GET(apiUrl + anime.url)

    private fun detailsParse(response: Response): SAnime {
        val anime = response.parseAs<AnimeInfoDto>()
        val languages = client.newCall(
            GET("${response.request.url}/language"),
        ).execute().parseAs<LanguagesDto>()
        return SAnime.create().apply {
            val useEnglish = preferences.getBoolean(PREF_USE_ENGLISH_KEY, PREF_USE_ENGLISH_DEFAULT)

            title = when {
                !anime.title_en.isNullOrBlank() && useEnglish -> anime.title_en
                else -> anime.title
            }.takeIf(String::isNotBlank)!!

            setUrlWithoutDomain("/${anime.slug}")
            thumbnail_url = "$baseUrl/${anime.poster.url}"
            genre = anime.genres.joinToString()
            status = anime.status.parseStatus()
            description = buildString {
                anime.synopsis?.let { append(it + "\n\n") }
                append("Available Dub Languages: ${languages.result.joinToString(", ") { t -> t.getLocale() }}\n")

                // Append season if it exists, saw errors in i.e. Black Cat without fix.
                anime.season?.let { seasonStr ->
                    append(
                        "Season: ${seasonStr.replaceFirstChar {
                            if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
                        }}\n",
                    )
                }

                // Safely append year if it exists
                anime.year?.let { append("Year: $it") }
            }
        }
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.newCall(relatedRequest(anime)).awaitSuccess().use(::relatedParse)
        return listOf(Related("Related", animes))
    }

    private fun relatedRequest(anime: SAnime) = GET(getAnimeUrl(anime))

    private fun relatedParse(response: Response): List<SAnime> {
        val document = response.asJsoup()
        return document.selectFirst("script:containsData(window.KAA)")?.data()?.let {
            kaaReturnRegex.find(it)?.groupValues?.get(1)
        }?.parseAs<KaaDto>(jsonWithoutQuote)?.fetch?.detail?.related
            ?.map { popularAnimeFromObject(it) }
            ?: emptyList()
    }

    private val kaaReturnRegex by lazy { Regex("""return (\{.*\})\}\(""") }
    private val jsonWithoutQuote by lazy {
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }

    // =============================== Search ===============================
    private fun searchParse(response: Response, page: Int): AnimesPage {
        val path = response.request.url.encodedPath
        return if (path.endsWith("api/fsearch") || path.endsWith("/anime")) {
            val data = response.parseAs<SearchResponseDto>()
            val animes = data.result.map(::popularAnimeFromObject)
            AnimesPage(animes, page < data.maxPage)
        } else if (path.endsWith("/recent")) {
            latestParse(response)
        } else {
            popularParse(response)
        }
    }

    private fun searchRequest(page: Int, query: String, filters: KickAssAnimeFilters.FilterSearchParams): Request {
        val newHeaders = headers.newBuilder()
            .add("Accept", "application/json, text/plain, */*")
            .add("Content-Type", "application/json")
            .add("Host", SEARCH_BASE_URL.toHttpUrl().host)
            .add("Referer", "$SEARCH_BASE_URL/search?q=$query")
            .build()

        if (filters.subPage.isNotBlank()) return GET("$SEARCH_BASE_URL/api/${filters.subPage}?page=$page", headers = newHeaders)

        val encodedFilters = if (filters.filters == "{}") "" else Base64.encodeToString(filters.filters.encodeToByteArray(), Base64.NO_WRAP)

        return if (query.isBlank()) {
            val url = buildString {
                append(SEARCH_BASE_URL)
                append("/api/anime")
                append("?page=$page")
                if (encodedFilters.isNotEmpty()) append("&filters=$encodedFilters")
            }

            GET(url, headers = newHeaders)
        } else {
            val data = buildJsonObject {
                put("page", page)
                put("query", query)
                if (encodedFilters.isNotEmpty()) put("filters", encodedFilters)
            }.toJsonRequestBody()

            POST("$SEARCH_BASE_URL/api/fsearch", body = data, headers = newHeaders)
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != SEARCH_BASE_URL.toHttpUrl().host && url.host !in OLD_HOSTS) {
                throw Exception("Unsupported url")
            }
            val slug = url.pathSegments.getOrNull(0)?.takeIf(String::isNotBlank)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$slug", filters)
        }
        if (query.startsWith(PREFIX_SEARCH)) {
            val slug = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$SEARCH_BASE_URL/api/show/$slug"))
                .awaitSuccess()
                .use(::searchAnimeBySlugParse)
        }
        val params = KickAssAnimeFilters.getSearchParameters(filters)
        return client.newCall(searchRequest(page, query, params))
            .awaitSuccess()
            .use { response ->
                searchParse(response, page)
            }
    }

    private fun searchAnimeBySlugParse(response: Response): AnimesPage {
        val details = detailsParse(response).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = KickAssAnimeFilters.FILTER_LIST

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestParse(response: Response): AnimesPage {
        val data = response.parseAs<RecentsResponseDto>()
        val animes = data.result.map(::popularAnimeFromObject)
        return AnimesPage(animes, data.hadNext)
    }

    private fun latestRequest(page: Int) = GET("$apiUrl/recent?type=all&page=$page")

    // ============================= Utilities ==============================
    private fun String.getLocale(): String = LOCALE.firstOrNull { it.first == this }?.second ?: ""

    private fun String.parseStatus() = when (this) {
        "finished_airing" -> SAnime.COMPLETED
        "currently_airing" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
                { Regex("""([\d,]+) [KMGTPE]B/s""").find(it.videoTitle)?.groupValues?.get(1)?.replace(",", ".")?.toFloatOrNull() ?: 0F },
            ),
        ).reversed()
    }

    companion object {
        // KAA has .al domain as primary, and others are redirects.
        // This change is necessary as it forces all search traffic to go through primary domain to ensure all domains have searching abilities.

        /**
         * Only the primary URL does the search, other domains are redirects to it.
         * Keep in sync with the default base URL and the deeplink host in build.gradle.kts.
         */
        private const val SEARCH_BASE_URL = "https://kaa.al"

        /** Old domains that redirect to the current one, still accepted in deeplinks. */
        private val OLD_HOSTS = setOf("kaa.lt", "kaa.to")

        private val SERVERS = arrayOf("VidStreaming", "CatStream", "BirdStream", "DuckStream")
        private val LOCALE = listOf(
            Pair("ja-JP", "Japanese"),
            Pair("en-US", "English"),
            Pair("es-ES", "Spanish (España)"),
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
        private val PREF_SERVER_VALUES = SERVERS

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
            entries = PREF_SERVER_VALUES
            entryValues = PREF_SERVER_VALUES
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
