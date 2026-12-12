package eu.kanade.tachiyomi.multisrc.jellyfin

import android.os.Build
import android.text.InputType
import android.util.Log
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilter.Sort.Selection
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * Theme for Jellyfin servers. The server URL comes from the extension's `source { baseUrl { custom(...) } }`
 * and the credentials from [defaultUsername] and [defaultPassword], optionally editable with [hasCustomAuthSettings].
 */
abstract class Jellyfin :
    AniSource(),
    UnmeteredSource,
    ConfigurableAnimeSource {

    override val supportsLatest = true

    protected open val defaultUsername: String = ""
    protected open val defaultPassword: String = ""
    protected open val hasCustomAuthSettings: Boolean = false

    protected val preferences by getPreferencesLazy()

    protected val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        namingStrategy = PascalCaseToCamelCase
    }

    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    protected val username: String
        get() = if (hasCustomAuthSettings) preferences.getString(PREF_USERNAME, defaultUsername) ?: defaultUsername else defaultUsername

    protected val password: String
        get() = if (hasCustomAuthSettings) preferences.getString(PREF_PASSWORD, defaultPassword) ?: defaultPassword else defaultPassword

    protected val deviceInfo by lazy {
        val deviceId = preferences.getString(PREF_DEVICE_ID, null)
            ?: UUID.randomUUID().toString().replace("-", "").take(16).also {
                preferences.edit().putString(PREF_DEVICE_ID, it).apply()
            }
        DeviceInfo("Aniyomi", "1.0.0", deviceId, Build.MODEL)
    }

    private val accessToken: String
        get() = preferences.getString(PREF_ACCESS_TOKEN, "")!!

    protected val userId: String
        get() = preferences.getString(PREF_USER_ID, "")!!

    /** The headers to play the stream at [url]: they carry the access token only if it belongs to that server. */
    protected fun streamHeaders(url: String): Headers = url.toHttpUrlOrNull()
        ?.let(::tokenFor)
        ?.let { Headers.headersOf("Authorization", buildAuthHeader(deviceInfo, it)) }
        ?: Headers.headersOf()

    /** The stream [url] with the access token as `ApiKey`, if the token belongs to that server. */
    protected fun streamUrl(url: String): String = withServerToken(url) ?: url

    private val loginLock = Any()
    private val loginMutex = Mutex()

    // ============================ Authentication ==========================

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = dns(Dns.SYSTEM).addInterceptor(::authenticate)

    private fun authenticate(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.encodedPath.endsWith("AuthenticateByName")) return chain.proceed(request)
        // The token belongs to the configured server: a request for another one (the setting changed meanwhile) gets none
        if (!request.url.isOnServer()) return chain.proceed(request)

        if (!hasSession()) {
            synchronized(loginLock) { if (!hasSession()) login() }
        }

        val usedToken = accessToken
        val response = chain.proceed(request.withAuthorization())
        if (response.code != 401) return response

        response.close()
        synchronized(loginLock) {
            // Another request may have logged in again already
            if (accessToken == usedToken) login()
        }
        return chain.proceed(request.withAuthorization())
    }

    private fun Request.withAuthorization(): Request = tokenFor(url)
        ?.let { newBuilder().header("Authorization", buildAuthHeader(deviceInfo, it)).build() }
        ?: this

    /** Whether this URL is on the [server]: same origin and under its base path, as two servers can share a host. */
    private fun HttpUrl.isUnder(server: HttpUrl): Boolean {
        if (scheme != server.scheme || host != server.host || port != server.port) return false
        val basePath = server.encodedPath.trimEnd('/')
        return encodedPath == basePath || encodedPath.startsWith("$basePath/")
    }

    private fun HttpUrl.isOnServer() = isUnder(baseUrl.toHttpUrl())

    /** The access token when [url] is on the server that issued it: the token never goes to another one. */
    private fun tokenFor(url: HttpUrl): String? {
        // One snapshot: the token and its server are saved together
        val saved = preferences.all
        val token = (saved[PREF_ACCESS_TOKEN] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val server = (saved[PREF_SESSION_SERVER] as? String)?.toHttpUrlOrNull() ?: return null
        return token.takeIf { url.isUnder(server) }
    }

    /** The server and credentials a login is made with, taken together as they can change while it runs. */
    private class LoginConfig(val baseUrl: String, val username: String, val password: String) {
        /** Tells which configuration a session belongs to, without keeping the password. */
        val stamp: String = MessageDigest.getInstance("SHA-256")
            .digest("$baseUrl\n$username\n$password".toByteArray())
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun loginConfig() = LoginConfig(baseUrl, username, password)

    private fun hasSession() = accessToken.isNotBlank() &&
        userId.isNotBlank() &&
        preferences.getString(PREF_SESSION_STAMP, null) == loginConfig().stamp

    private fun loginRequest(config: LoginConfig): Request = POST(
        "${config.baseUrl}/Users/AuthenticateByName",
        Headers.headersOf("Authorization", buildAuthHeader(deviceInfo)),
        LoginRequestDto(config.username, config.password).toJsonRequestBody(json),
    )

    private fun login() {
        val config = loginConfig()
        client.newCall(loginRequest(config)).execute().use { saveSession(it, config) }
    }

    // Stamped with the configuration the login was made with: if it changed meanwhile, the session does not match it
    private fun saveSession(response: Response, config: LoginConfig) {
        if (!response.isSuccessful) throw IOException("Login failed: ${response.code}")
        val login = response.parseAs<LoginDto>(json)
        preferences.edit()
            .putString(PREF_ACCESS_TOKEN, login.accessToken)
            .putString(PREF_USER_ID, login.sessionInfo.userId)
            .putString(PREF_SESSION_STAMP, config.stamp)
            .putString(PREF_SESSION_SERVER, config.baseUrl)
            .apply()
    }

    /** Logs in when there is no session yet, as the URLs of the requests are built from the user ID. */
    protected suspend fun ensureLoggedIn() {
        // The settings can change while a login runs, and its session then belongs to the old ones: log in again
        repeat(LOGIN_ATTEMPTS) {
            if (hasSession()) return
            loginMutex.withLock {
                if (!hasSession()) {
                    val config = loginConfig()
                    client.newCall(loginRequest(config)).await().use { saveSession(it, config) }
                }
            }
        }
        if (!hasSession()) throw IOException("The server settings changed while logging in")
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        ensureLoggedIn()
        val url = getItemsUrl((page - 1) * PAGE_SIZE).newBuilder()
            .addQueryParameter("SortBy", "DateCreated,SortName")
            .addQueryParameter("SortOrder", "Descending")
            .build()
        return parseItemsPage(url, page)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        ensureLoggedIn()
        val url = getItemsUrl((page - 1) * PAGE_SIZE).newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("SearchTerm", query)
            filters.forEach { applyFilter(this, it) }
        }.build()
        return parseItemsPage(url, page)
    }

    protected open fun applyFilter(builder: HttpUrl.Builder, filter: AnimeFilter<*>) {
        when (filter) {
            is CategoryFilter -> if (filter.toValue().isNotBlank()) builder.setQueryParameter("ParentId", filter.toValue())

            is SortFilter -> {
                builder.setQueryParameter("SortBy", filter.toSortValue())
                builder.setQueryParameter("SortOrder", if (filter.isAscending()) "Ascending" else "Descending")
            }

            else -> {}
        }
    }

    protected open fun getItemsUrl(startIndex: Int): HttpUrl = "$baseUrl/Users/$userId/Items".toHttpUrl().newBuilder()
        .addQueryParameter("StartIndex", startIndex.toString())
        .addQueryParameter("Limit", PAGE_SIZE.toString())
        .addQueryParameter("Recursive", "true")
        .addQueryParameter("IncludeItemTypes", "Movie,Series")
        .addQueryParameter("ImageTypeLimit", "1")
        .addQueryParameter("EnableImageTypes", "Primary")
        .build()

    protected open suspend fun parseItemsPage(url: HttpUrl, page: Int): AnimesPage {
        val items = client.get(url).parseAs<ItemListDto>(json)
        val animeList = items.items.map { it.toSAnime(baseUrl) }
        return AnimesPage(animeList, PAGE_SIZE * page < items.totalRecordCount)
    }

    /** Every item of [url], fetched [limit] at a time as the server returns that many at most. */
    protected suspend fun fetchAllItems(url: HttpUrl, limit: Int = 100): List<ItemDto> {
        val items = mutableListOf<ItemDto>()
        while (true) {
            val pageUrl = url.newBuilder()
                .setQueryParameter("StartIndex", items.size.toString())
                .setQueryParameter("Limit", limit.toString())
                .build()
            val page = client.get(pageUrl).parseAs<ItemListDto>(json)
            items += page.items
            if (page.items.isEmpty() || items.size >= page.totalRecordCount) return items
        }
    }

    // =========================== Details & Episodes =======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // The URLs of the anime and episodes hold the server and user they were saved with: rebuild them for the current ones
    protected fun itemId(url: String) = url.substringBefore('#').substringBefore('?').substringAfterLast('/')

    protected fun itemUrl(url: String): HttpUrl.Builder = "$baseUrl/Users/$userId/Items".toHttpUrl().newBuilder().addPathSegment(itemId(url))

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        ensureLoggedIn()
        val url = itemUrl(anime.url).addQueryParameter("Fields", DETAILS_FIELDS).build()
        return client.get(url).parseAs<ItemDto>(json).toSAnime(baseUrl)
    }

    protected open suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        ensureLoggedIn()
        val items = if (anime.url.substringAfter('#', "").startsWith("series")) {
            val url = "$baseUrl/Shows/${itemId(anime.url)}/Episodes".toHttpUrl().newBuilder()
                .addQueryParameter("UserId", userId)
                .addQueryParameter("Fields", EPISODE_FIELDS)
                .build()
            client.get(url).parseAs<ItemListDto>(json).items
        } else {
            val url = itemUrl(anime.url).addQueryParameter("Fields", EPISODE_FIELDS).build()
            listOf(client.get(url).parseAs<ItemDto>(json))
        }
        // The episode list is sorted descending, the server returns it ascending
        return items.map { it.toEpisode() }.reversed()
    }

    protected fun ItemDto.toEpisode(): SEpisode = toSEpisode(
        baseUrl = baseUrl,
        showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true),
        showSummary = preferences.getBoolean(PREF_SHOW_SUMMARY_KEY, true),
        episodeTemplate = preferences.getString(PREF_EPISODE_NAME_TEMPLATE_KEY, PREF_EPISODE_NAME_TEMPLATE_DEFAULT) ?: PREF_EPISODE_NAME_TEMPLATE_DEFAULT,
    )

    // =============================== Web URLs =============================

    override fun getAnimeUrl(anime: SAnime): String = webUrl(anime.url)

    override fun getEpisodeUrl(episode: SEpisode): String = webUrl(episode.url)

    private fun webUrl(url: String) = "$baseUrl/web/index.html#!/details?id=${itemId(url)}"

    // ================================ Related =============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        ensureLoggedIn()
        val url = "$baseUrl/Items/${itemId(anime.url)}/Similar".toHttpUrl().newBuilder()
            .addQueryParameter("UserId", userId)
            .addQueryParameter("Limit", "12")
            .build()
        val similar = client.get(url).parseAs<ItemListDto>(json).items.map { it.toSAnime(baseUrl) }
        return if (similar.isEmpty()) emptyList() else listOf(Related("Similar", similar))
    }

    // ============================== Hosters & Videos ======================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = fetchVideos(episode).toHosterList()

    protected open suspend fun fetchVideos(episode: SEpisode): List<Video> {
        ensureLoggedIn()
        val detailUrl = itemUrl(episode.url).addQueryParameter("Fields", "MediaSources").build()
        val item = client.get(detailUrl).parseAs<ItemDto>(json)

        val mediaSources = item.mediaSources
        if (mediaSources.isNullOrEmpty()) {
            return listOf(
                streamUrl("$baseUrl/Videos/${item.id}/stream?static=true&MediaSourceId=${item.id}").let {
                    Video(videoUrl = it, videoTitle = "Source", headers = streamHeaders(it))
                },
            )
        }

        return mediaSources.mapIndexed { index, source ->
            val sourceId = source.id ?: item.id
            val container = source.container?.takeIf { it.isNotBlank() } ?: "mkv"
            val videoStream = source.mediaStreams?.firstOrNull { it.isType("Video") }
            val height = videoStream?.height
            val title = source.name?.takeIf { it.isNotBlank() }
                ?: height?.let { "${it}p ($container)" }
                ?: "Source ${index + 1} (${container.uppercase()})"

            val videoUrl = streamUrl("$baseUrl/Videos/${item.id}/stream.$container?static=true&MediaSourceId=$sourceId")
            Video(
                videoUrl = videoUrl,
                videoTitle = title,
                headers = streamHeaders(videoUrl),
                resolution = height,
                bitrate = videoStream?.bitRate,
                subtitleTracks = subtitleTracks(item.id, source),
            )
        }
    }

    /** The external subtitles of a media [source] of the item [itemId], as tracks the player can load. */
    protected fun subtitleTracks(itemId: String, source: MediaDto): List<Track> {
        val sourceId = source.id ?: itemId
        return source.mediaStreams.orEmpty()
            .filter { it.isType("Subtitle") && (it.isExternal == true || !it.deliveryUrl.isNullOrBlank()) }
            .mapNotNull { subtitle ->
                val subtitleIndex = subtitle.index ?: return@mapNotNull null
                val deliveryUrl = subtitle.deliveryUrl
                val subtitleUrl = if (!deliveryUrl.isNullOrBlank()) {
                    val absolute = if (deliveryUrl.startsWith("http")) deliveryUrl else "$baseUrl$deliveryUrl"
                    withServerToken(absolute) ?: return@mapNotNull null
                } else {
                    withServerToken("$baseUrl/Videos/$itemId/$sourceId/Subtitles/$subtitleIndex/Stream.vtt") ?: return@mapNotNull null
                }
                val lang = subtitle.displayTitle?.takeIf { it.isNotBlank() }
                    ?: subtitle.title?.takeIf { it.isNotBlank() }
                    ?: subtitle.language?.takeIf { it.isNotBlank() }
                    ?: "Subtitle ${subtitleIndex + 1}"
                Track(url = subtitleUrl, lang = lang)
            }
    }

    /**
     * The [url] with the access token added when it is on the server: the token must not go to another host.
     * Jellyfin 10.11 and later ignore the legacy `api_key` parameter by default, while 10.7 and later read `ApiKey`.
     */
    private fun withServerToken(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val token = tokenFor(parsed)
        if (token == null || parsed.queryParameter("ApiKey") != null || parsed.queryParameter("api_key") != null) return parsed.toString()
        return parsed.newBuilder().addQueryParameter("ApiKey", token).build().toString()
    }

    // ============================== Filters ===============================

    protected val allOption = listOf("All" to "")

    protected val categories = OptionsCache("pref_cached_categories", allOption) { server ->
        ensureLoggedIn()
        val views = client.get("$server/Users/$userId/Views").parseAs<ItemListDto>(json)
        allOption + views.items.map { it.name to it.id }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        buildList {
            if (!categories.isLoaded) add(AnimeFilter.Header("Press 'Reset' to load the categories"))
            add(CategoryFilter(categories.get()))
            add(SortFilter())
        },
    )

    protected class CategoryFilter(private val categories: List<Pair<String, String>>) : AnimeFilter.Select<String>("Category", categories.map { it.first }.toTypedArray()) {
        fun toValue() = categories[state].second
    }

    protected class SortFilter : AnimeFilter.Sort("Sort by", arrayOf("Name", "Date Added", "Premiere Date"), Selection(0, false)) {
        fun toSortValue() = SORTABLES[state?.index ?: 0]
        fun isAscending() = state?.ascending ?: false
    }

    /**
     * Name to ID options of a filter that the server provides, saved in the preferences for the server and user
     * they were loaded for. [get] returns [placeholder] and loads them in the background until they are saved.
     */
    protected inner class OptionsCache(
        private val prefKey: String,
        private val placeholder: List<Pair<String, String>>,
        private val fetch: suspend (server: String) -> List<Pair<String, String>>,
    ) {
        @Volatile
        private var memory: Pair<String, List<Pair<String, String>>>? = null
        private var job: Job? = null

        val isLoaded: Boolean get() = load() != null

        fun get(): List<Pair<String, String>> = load() ?: placeholder.also { refresh() }

        private fun key(server: String = baseUrl) = "$prefKey|$server|$username"

        private fun load(): List<Pair<String, String>>? {
            val key = key()
            memory?.takeIf { it.first == key }?.let { return it.second }
            val saved = preferences.getString(key, null)?.let {
                runCatching { it.parseAs<List<OptionDto>>() }.getOrNull()
            } ?: return null
            return saved.map { it.name to it.id }.also { memory = key to it }
        }

        @Synchronized
        private fun refresh() {
            if (job?.isActive == true) return
            job = scope.launch {
                try {
                    // The fetch is bound to the server of the key, and the options are dropped if the user changed meanwhile
                    val server = baseUrl
                    val key = key(server)
                    val options = fetch(server)
                    if (key() != key) return@launch
                    preferences.edit().putString(key, options.map { OptionDto(it.first, it.second) }.toJsonString()).apply()
                    memory = key to options
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load $prefKey", e)
                }
            }
        }
    }

    @Serializable
    private class OptionDto(val name: String, val id: String)

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        if (hasCustomAuthSettings) {
            screen.addEditTextPreference(
                key = PREF_USERNAME,
                default = defaultUsername,
                title = "Username",
                summary = "Login username (default: $defaultUsername)",
            )
            screen.addEditTextPreference(
                key = PREF_PASSWORD,
                default = defaultPassword,
                title = "Password",
                summary = "Login password",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            )
        }

        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            default = true,
            title = "Show episode thumbnails",
            summary = "Fetch and display thumbnail images in the episode list.",
        )

        screen.addSwitchPreference(
            key = PREF_SHOW_SUMMARY_KEY,
            default = true,
            title = "Show episode summaries",
            summary = "Fetch and display summaries in the episode list.",
        )

        screen.addEditTextPreference(
            key = PREF_EPISODE_NAME_TEMPLATE_KEY,
            default = PREF_EPISODE_NAME_TEMPLATE_DEFAULT,
            title = "Episode title format",
            summary = "Format template for episode titles (default: $PREF_EPISODE_NAME_TEMPLATE_DEFAULT)",
        )
    }

    companion object {
        protected const val PAGE_SIZE = 20

        private const val TAG = "Jellyfin"

        private const val LOGIN_ATTEMPTS = 2

        private const val EPISODE_FIELDS = "DateCreated,OriginalTitle,SortName,Overview,ParentIndexNumber,MediaSources,BackdropImageTags"

        private const val DETAILS_FIELDS = "Genres,Studios,Overview,ProductionYear,CommunityRating,OfficialRating,MediaSources,Tags,Taglines,CriticRating,ProductionLocations,People"

        private val SORTABLES = arrayOf("SortName", "DateCreated", "ProductionYear")

        private const val PREF_USERNAME = "pref_username"
        private const val PREF_PASSWORD = "pref_password"
        private const val PREF_ACCESS_TOKEN = "access_token"
        private const val PREF_USER_ID = "user_id"
        private const val PREF_DEVICE_ID = "device_id"
        private const val PREF_SESSION_STAMP = "session_stamp"
        private const val PREF_SESSION_SERVER = "session_server"
        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_SHOW_SUMMARY_KEY = "pref_show_summary"
        private const val PREF_EPISODE_NAME_TEMPLATE_KEY = "pref_episode_name_template"
        private const val PREF_EPISODE_NAME_TEMPLATE_DEFAULT = "{seasonShort}{numberShort} - {title}"
    }
}
