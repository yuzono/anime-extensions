package eu.kanade.tachiyomi.animeextension.en.anidb

import android.util.LruCache
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeSeasonUpdate
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Source
abstract class AniDB :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    override val relatedAnimeBySearch = false

    private val preferences by getPreferencesLazy()

    private val deviceModel by lazy { preferences.kyotoDeviceModel() }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(KyotoInterceptor { deviceModel })

    private val playlistUtils by lazy {
        PlaylistUtils(client, headers)
    }

    private val postCache by lazy { LruCache<Long, PostDto>(POST_CACHE_SIZE) }

    // Keyed by episode url: the episode list already carries each episode's servers
    private val serverCache by lazy { LruCache<String, List<ServerDto>>(SERVER_CACHE_SIZE) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSectionAnime(POPULAR_SECTION)

    private fun popularRequest(page: Int): Request = GET("$baseUrl/api/home", headers)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPostsPage(latestRequest(page))

    private fun latestRequest(page: Int): Request = GET("$baseUrl/api/latest?page=$page", headers)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host == LEGACY_HOST && url.pathSegments.firstOrNull() == "anime") {
            val anime = fetchPost(url.encodedPath.toPostId()).toSAnime()
            return AnimesPage(listOf(anime), false)
        }

        if (query.isBlank()) {
            val section = filters.firstInstanceOrNull<Filters.SectionFilter>()
            if (section != null && !section.isDefault()) return getSectionAnime(section.toUriPart())
        }

        return getPostsPage(searchRequest(page, query, filters))
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            val url = "$baseUrl/api/search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("page", page.toString())
                .build()
            return GET(url, headers)
        }

        val categoryId = filters.firstInstanceOrNull<Filters.GenreFilter>()?.takeUnless { it.isDefault() }?.toUriPart()
            ?: filters.firstInstanceOrNull<Filters.ThemeFilter>()?.takeUnless { it.isDefault() }?.toUriPart()
            ?: return latestRequest(page)

        return GET("$baseUrl/api/category?id=$categoryId&page=$page", headers)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Filters are ignored when searching by text"),
        AnimeFilter.Header("Only one applies: Section, then Genre, then Theme"),
        Filters.SectionFilter(),
        Filters.GenreFilter(),
        Filters.ThemeFilter(),
    )

    // =========================== Anime Details ============================

    private fun detailsRequest(anime: SAnime): Request = postRequest(anime.url.toPostId())

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedAnime = response.parseAs<PostDto>().toSAnime().apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================== Episodes ==============================

    private fun episodeRequest(anime: SAnime): Request = apiRequest("/episodes", "id" to anime.url.toPostId().toString())

    private fun episodesParse(response: Response): List<SEpisode> {
        val postId = (response.request.body as FormBody).value(0)
        val episodes = response.parseAs<EpisodesResponse>().list.orEmpty()

        val minEpNumber = episodes.mapNotNull { it.number.toFloatOrNull() }.minOrNull() ?: 0f
        val offset = if (minEpNumber > 1f) minEpNumber - 1f else 0f

        return episodes.map { ep -> ep.toSEpisode(postId, offset).also { serverCache.put(it.url, ep.servers.orEmpty()) } }.reversed()
    }

    // ============================== Seasons ===============================

    private fun seasonRequest(anime: SAnime): Request = apiRequest("/seasons", "id" to anime.url.toPostId().toString())

    private fun seasonsParse(response: Response): List<SAnime> = response.parseAs<SeasonsResponse>().list.orEmpty()
        .map { it.toSAnime() }

    override suspend fun fetchAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        if (!fetchDetails && !fetchSeasons) return SAnimeSeasonUpdate(anime = anime, seasons = seasons)

        var updatedAnime = anime
        var updatedSeasons = seasons
        if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use { response ->
                updatedAnime = response.parseAs<PostDto>().toSAnime().apply { url = anime.url }
            }
        }
        if (fetchSeasons) {
            client.newCall(seasonRequest(anime)).awaitSuccess().use { response ->
                updatedSeasons = seasonsParse(response)
            }
        }
        return SAnimeSeasonUpdate(updatedAnime, updatedSeasons)
    }

    // Existing posts contain episodes, so expose sibling seasons through related entries.
    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val postId = anime.url.toPostId()
        return listOf(Related("Seasons", getSeasonList(anime).filter { it.url.toPostId() != postId }))
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val servers = serverCache[episode.url]?.takeIf { it.isNotEmpty() }
        if (servers != null) return servers.toHosters(episode.url.substringBefore('/'))

        client.newCall(hosterRequest(episode)).awaitSuccess().use { response ->
            return parseHosters(response)
        }
    }

    private fun hosterRequest(episode: SEpisode): Request {
        val postId = episode.url.substringBefore('/')
        val episodeId = episode.url.substringAfter('/', missingDelimiterValue = "")
        require(episodeId.isNotEmpty()) { "Stale episode entry, refresh the episode list" }
        return apiRequest("/servers", "id" to postId, "episode" to episodeId)
    }

    private fun parseHosters(response: Response): List<Hoster> = response.parseAs<ServerListDto>().list.orEmpty()
        .toHosters((response.request.body as FormBody).value(0))

    // Server ids are "<episodeId>/<language code>", and each one is listed twice ("Server #1", "Server #2")
    private fun List<ServerDto>.toHosters(postId: String): List<Hoster> = distinctBy { it.id }.map { server ->
        val langCode = server.id.substringAfterLast('/')
        Hoster(
            hosterUrl = "$postId/${server.id}",
            hosterName = LANGUAGES[langCode] ?: langCode.uppercase(),
            internalData = langCode,
        )
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val langPref = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        return sortedByDescending { it.internalData == langPref }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val postId = hoster.hosterUrl.substringBefore('/')
        val serverId = hoster.hosterUrl.substringAfter('/')
        val stream = client.newCall(apiRequest("/stream", "id" to postId, "server" to serverId))
            .awaitSuccess().parseAs<StreamResponse>()
        val link = stream.link?.takeIf { it.isNotBlank() } ?: return emptyList()
        val subtitles = stream.subtitles.orEmpty().mapNotNull { it.toTrack() }

        return playlistUtils.extractFromHls(
            playlistUrl = link,
            subtitleList = subtitles,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val qualityPref = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(qualityPref) }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES.toTypedArray()
            entryValues = PREF_QUALITY_ENTRIES.toTypedArray()
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            screen.addPreference(this)
        }

        ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = PREF_LANG_TITLE
            entries = PREF_LANG_ENTRIES.toTypedArray()
            entryValues = PREF_LANG_VALUES.toTypedArray()
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
            screen.addPreference(this)
        }
    }

    // ============================= Utilities ==============================

    private suspend fun getSectionAnime(name: String): AnimesPage {
        val posts = client.get(popularRequest(1).url)
            .parseAs<HomeDto>().sections
            .firstOrNull { it.name == name }
            ?.posts.orEmpty()
        return AnimesPage(posts.toSAnimeList(), false)
    }

    private suspend fun getPostsPage(request: Request): AnimesPage {
        val posts = client.get(request.url).parseAs<PostListDto>().posts
        return AnimesPage(posts.toSAnimeList(), posts.size >= PAGE_SIZE)
    }

    // List endpoints only return ids and posters, so titles come from each post
    private suspend fun List<PostItemDto>.toSAnimeList(): List<SAnime> = parallelCatchingMapNotNull { fetchPost(it.id).toSAnime() }

    private suspend fun fetchPost(id: Long): PostDto = postCache[id]
        ?: client.get(postRequest(id).url).parseAs<PostDto>()
            .also { postCache.put(id, it) }

    private fun postRequest(id: Long): Request = GET("$baseUrl/api/post?id=$id", headers)

    private fun apiRequest(path: String, vararg fields: Pair<String, String>): Request {
        val body = FormBody.Builder().apply {
            fields.forEach { (name, value) -> add(name, value) }
        }.build()
        return Request.Builder().url("$PLAY_URL$path").post(body).build()
    }

    // Entries saved from the old site use "/anime/<slug>-<id>", where post id = id + 1e9
    private fun String.toPostId(): Long {
        val id = POST_ID_REGEX.find(trimEnd('/'))?.value?.toLong()
            ?: throw IllegalArgumentException("Invalid AniDB URL: $this")
        return if (id < POST_ID_OFFSET) id + POST_ID_OFFSET else id
    }

    companion object {
        // Keep in sync with the deeplink host in build.gradle.kts
        private const val LEGACY_HOST = "anidb.app"
        private const val POPULAR_SECTION = "Most Popular"
        private const val POST_ID_OFFSET = 1_000_000_000L
        private const val POST_CACHE_SIZE = 300
        private const val SERVER_CACHE_SIZE = 2000
        private const val PAGE_SIZE = 30

        private val POST_ID_REGEX = Regex("""\d+$""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred Quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "360p")

        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_TITLE = "Preferred Language"
        private const val PREF_LANG_DEFAULT = "jpn"
        private val LANGUAGES = mapOf(
            "jpn" to "Japanese",
            "eng" to "English",
            "chi" to "Chinese",
            "kor" to "Korean",
        )
        private val PREF_LANG_ENTRIES = LANGUAGES.values.toList()
        private val PREF_LANG_VALUES = LANGUAGES.keys.toList()
    }
}
