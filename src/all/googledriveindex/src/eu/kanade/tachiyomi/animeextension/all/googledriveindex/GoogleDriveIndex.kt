package eu.kanade.tachiyomi.animeextension.all.googledriveindex

import android.content.SharedPreferences
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.widget.Button
import android.widget.EditText
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.formatBytes
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class GoogleDriveIndex :
    AniSource(),
    ConfigurableAnimeSource {

    override val baseUrl: String
        get() = preferences.domainList.split(",").first().trim().removeName()

    // Next-page token of each list, so popular and search don't continue each other
    private val pageTokens = ConcurrentHashMap<String, String>()

    // Hosts running an older worker, which only reads form bodies
    private val formHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        var request = chain.request()

        if (request.url.username.isNotBlank() && request.url.password.isNotBlank()) {
            val credential = Credentials.basic(request.url.username, request.url.password)
            request = request.newBuilder()
                .header("Authorization", credential)
                .build()

            val newUrl = request.url.newBuilder()
                .username("")
                .password("")
                .build()

            request = request.newBuilder()
                .url(newUrl)
                .build()
        }

        chain.proceed(request)
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        // The preference can change while the request runs
        val driveUrl = baseUrl
        require(driveUrl.isNotEmpty()) { "Enter drive path(s) in extension settings." }
        require(driveUrl.toHttpUrl().host != "drive.google.com") {
            "This extension is only for Google Drive Index sites, not drive.google.com folders."
        }

        val tokenKey = "popular $driveUrl"
        val pageToken = if (page == 1) "" else pageTokens[tokenKey].orEmpty()
        val popHeaders = headers.newBuilder()
            .add("Accept", "*/*")
            .add("Host", driveUrl.toHttpUrl().host)
            .add("Origin", "https://${driveUrl.toHttpUrl().host}")
            .add("Referer", driveUrl.asReferer())
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        val listRequest = IndexRequest(password = "", pageToken = pageToken, pageIndex = page - 1)

        return parsePage(postIndex(driveUrl.toHttpUrl(), popHeaders, listRequest), driveUrl, tokenKey)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val urlFilter = filterList.firstInstance<URLFilter>()

        if (urlFilter.state.isNotEmpty()) return addSinglePage(urlFilter.state)

        require(baseUrl.isNotEmpty()) { "Enter drive path(s) in extension settings." }
        require(baseUrl.toHttpUrl().host != "drive.google.com") {
            "This extension is only for Google Drive Index sites, not drive.google.com folders."
        }

        val serverUrl = filterList.firstInstance<ServerFilter>().toUriPart()

        val tokenKey = "search $serverUrl $query"
        val pageToken = if (page == 1) "" else pageTokens[tokenKey].orEmpty()
        val searchHeaders = headers.newBuilder()
            .add("Accept", "*/*")
            .add("Host", serverUrl.toHttpUrl().host)
            .add("Origin", "https://${serverUrl.toHttpUrl().host}")
            .add("X-Requested-With", "XMLHttpRequest")

        val (url, body) = if (query.isBlank()) {
            searchHeaders.add("Referer", serverUrl.asReferer())
            serverUrl.toHttpUrl() to IndexRequest(password = "", pageToken = pageToken, pageIndex = page - 1)
        } else {
            val cleanQuery = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://${serverUrl.toHttpUrl().hostAndCred()}/${serverUrl.toHttpUrl().pathSegments[0]}search"
            searchHeaders.add("Referer", "$searchUrl?q=$cleanQuery")
            searchUrl.toHttpUrl() to IndexRequest(q = query, pageToken = pageToken, pageIndex = page - 1)
        }

        return parsePage(postIndex(url, searchHeaders.build(), body), url.toString(), tokenKey)
    }

    private fun addSinglePage(inputUrl: String): AnimesPage {
        val match = URL_REGEX.matchEntire(inputUrl) ?: throw Exception("Invalid url")
        val anime = SAnime.create().apply {
            title = match.groups["name"]?.value?.substringAfter("[")?.substringBeforeLast("]") ?: "Folder"
            url = LinkData(
                type = "multi",
                url = match.groups["url"]!!.value,
                fragment = inputUrl.removeName().toHttpUrl().encodedFragment,
            ).toJsonString()
            thumbnail_url = ""
        }
        return AnimesPage(listOf(anime), false)
    }

    // ============================== FILTERS ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search will only search inside selected server"),
        ServerFilter(getDomains()),
        AnimeFilter.Header("Add single folder"),
        URLFilter(),
    )

    private class ServerFilter(domains: Array<Pair<String, String>>) :
        UriPartFilter(
            "Select server",
            domains,
        )

    private fun getDomains(): Array<Pair<String, String>> {
        if (preferences.domainList.isBlank()) return emptyArray()
        return preferences.domainList.split(",").map(String::trim).map {
            val match = URL_REGEX.matchEntire(it)!!
            val name = match.groups["name"]
                ?.value?.substringAfter("[")?.substringBeforeLast("]")
            Pair(name ?: it.toHttpUrl().encodedPath, it.removeName())
        }.toTypedArray()
    }

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class URLFilter : AnimeFilter.Text("Url")

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val linkData = resolveLinkData(anime.url.parseAs())
        return SAnimeUpdate(
            anime = if (fetchDetails) fetchDetails(anime, linkData) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(linkData) else episodes,
        )
    }

    // A search result only stores the file id, so open the search it came from
    override fun getAnimeUrl(anime: SAnime): String {
        val linkData = anime.url.parseAs<LinkData>()
        return if (linkData.type == "search") linkData.url.parseAs<IdUrl>().referer else linkData.url
    }

    /** Search results only store the file id: look up its path. */
    private suspend fun resolveLinkData(parsed: LinkData): LinkData {
        if (parsed.type != "search") return parsed

        val idParsed = parsed.url.parseAs<IdUrl>()
        val id2pathHeaders = headers.newBuilder()
            .add("Accept", "*/*")
            .add("Host", idParsed.url.toHttpUrl().host)
            .add("Origin", "https://${idParsed.url.toHttpUrl().host}")
            .add("Referer", URLEncoder.encode(idParsed.referer, "UTF-8"))
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        val path = postIndex((idParsed.url + "id2path").toHttpUrl(), id2pathHeaders, IndexRequest(id = idParsed.id))
            .use { it.body.string() }

        // Current workers answer {"path": "/<n>:/<path>"}, older ones the bare path within the drive
        val url = if (path.isJson()) {
            val fullPath = path.parseAs<IdPath>().path ?: throw Exception("File not found")
            idParsed.url.substringBeforeLast("/") + fullPath
        } else {
            idParsed.url + path
        }

        return LinkData(idParsed.type, url, parsed.info)
    }

    private suspend fun fetchDetails(anime: SAnime, linkData: LinkData): SAnime {
        if (linkData.type == "single") {
            return anime
        }

        var newToken: String? = ""
        var newPageIndex = 0
        while (newToken != null) {
            val popHeaders = headers.newBuilder()
                .add("Accept", "*/*")
                .add("Host", linkData.url.toHttpUrl().host)
                .add("Origin", "https://${linkData.url.toHttpUrl().host}")
                .add("Referer", URLEncoder.encode(linkData.url, "UTF-8"))
                .add("X-Requested-With", "XMLHttpRequest")
                .build()

            val listRequest = IndexRequest(password = "", pageToken = newToken, pageIndex = newPageIndex)

            val parsed = postIndex(linkData.url.toHttpUrl(), popHeaders, listRequest)
                .parseAs<ResponseData> { it.decodeIndex() }

            parsed.data.files.forEach { item ->
                if (item.mimeType.startsWith("image/") && item.name.startsWith("cover", true)) {
                    anime.thumbnail_url = joinUrl(linkData.url, item.name)
                }

                if (item.name.equals("details.json", true)) {
                    val details = client.get(joinUrl(linkData.url, item.name)).parseAs<Details>()
                    details.title?.let { anime.title = it }
                    details.author?.let { anime.author = it }
                    details.artist?.let { anime.artist = it }
                    details.description?.let { anime.description = it }
                    details.genre?.let { anime.genre = it.joinToString() }
                    details.status?.let { anime.status = it.toIntOrNull() ?: SAnime.UNKNOWN }
                }
            }

            newToken = parsed.nextPageToken
            newPageIndex += 1
        }

        return anime
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(linkData: LinkData): List<SEpisode> {
        val episodeList = mutableListOf<SEpisode>()
        var counter = 1
        val maxRecursionDepth = linkData.fragment?.substringBefore(",")?.toInt() ?: 2
        val (start, stop) = if (linkData.fragment?.contains(",") == true) {
            linkData.fragment.substringAfter(",").split(",").map { it.toInt() }
        } else {
            listOf(null, null)
        }

        if (linkData.type == "single") {
            val titleName = linkData.url.toHttpUrl().pathSegments.last()
            episodeList.add(
                SEpisode.create().apply {
                    name = if (preferences.trimEpisodeName) titleName.trimInfo() else titleName
                    url = linkData.url
                    episode_number = 1F
                    date_upload = -1L
                    scanlator = linkData.info
                },
            )
        }

        if (linkData.type == "multi") {
            val basePathCounter = linkData.url.toHttpUrl().pathSize

            suspend fun traverseDirectory(url: String, recursionDepth: Int = 0) {
                if (recursionDepth == maxRecursionDepth) return
                var newToken: String? = ""
                var newPageIndex = 0

                while (newToken != null) {
                    val popHeaders = headers.newBuilder()
                        .add("Accept", "*/*")
                        .add("Host", url.toHttpUrl().host)
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", URLEncoder.encode(url, "UTF-8"))
                        .add("X-Requested-With", "XMLHttpRequest")
                        .build()

                    val listRequest = IndexRequest(password = "", pageToken = newToken, pageIndex = newPageIndex)

                    val parsed = postIndex(url.toHttpUrl(), popHeaders, listRequest)
                        .parseAs<ResponseData> { it.decodeIndex() }

                    parsed.data.files.forEach { item ->
                        if (item.mimeType.endsWith("folder")) {
                            val newUrl = joinUrl(url, item.name).addSuffix("/")
                            traverseDirectory(newUrl, recursionDepth + 1)
                        }
                        if (item.mimeType.startsWith("video/")) {
                            if (start != null && maxRecursionDepth == 1 && counter < start) {
                                counter++
                                return@forEach
                            }
                            if (stop != null && maxRecursionDepth == 1 && counter > stop) return

                            val epUrl = joinUrl(url, item.name)
                            val paths = epUrl.toHttpUrl().pathSegments

                            // Get season stuff
                            val season = if (paths.size == basePathCounter) {
                                ""
                            } else {
                                paths[basePathCounter - 1]
                            }
                            val seasonInfo = if (SEASON_INFO_REGEX.containsMatchIn(season)) {
                                "${SEASON_INFO_REGEX.find(season)!!.groups[1]!!.value} • "
                            } else {
                                ""
                            }

                            // Get other info
                            val extraInfo = if (paths.size > basePathCounter) {
                                "/" + paths.subList(basePathCounter - 1, paths.size - 1).joinToString("/") { it.trimInfo() }
                            } else {
                                "/"
                            }
                            val size = item.size?.toLongOrNull()?.formatBytes()

                            episodeList.add(
                                SEpisode.create().apply {
                                    name = if (preferences.trimEpisodeName) item.name.trimInfo() else item.name
                                    this.url = epUrl
                                    scanlator = "${if (size == null) "" else "$size"} • $seasonInfo$extraInfo"
                                    date_upload = -1L
                                    episode_number = counter.toFloat()
                                },
                            )
                            counter++
                        }
                    }

                    newToken = parsed.nextPageToken
                    newPageIndex += 1
                }
            }

            traverseDirectory(linkData.url)
        }

        return episodeList.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = fetchVideos(episode).toHosterList()

    private suspend fun fetchVideos(episode: SEpisode): List<Video> {
        val url = episode.url

        // Not every index has a view page: fall back to the file url
        val doc = client.get("$url?a=view", ensureSuccess = false).useAsJsoup()

        val script = doc.selectFirst("script:containsData(videodomain)")?.data()
            ?: doc.selectFirst("script:containsData(downloaddomain)")?.data()
            ?: return listOf(Video(videoUrl = url, videoTitle = "Video"))

        if (script.contains("\"second_domain_for_dl\":false")) {
            return listOf(Video(videoUrl = url, videoTitle = "Video"))
        }

        val domainUrl = if (script.contains("videodomain", true)) {
            script
                .substringAfter("\"videodomain\":\"")
                .substringBefore("\"")
        } else {
            script
                .substringAfter("\"downloaddomain\":\"")
                .substringBefore("\"")
        }

        val videoUrl = if (domainUrl.isBlank()) {
            url
        } else {
            domainUrl + url.toHttpUrl().encodedPath
        }

        return listOf(Video(videoUrl = videoUrl, videoTitle = "Video"))
    }

    // ============================= Utilities ==============================
    private fun HttpUrl.hostAndCred(): String = if (this.password.isNotBlank() && this.username.isNotBlank()) {
        "${this.encodedUsername}:${this.encodedPassword}@${this.host}"
    } else {
        this.host
    }

    private fun joinUrl(path1: String, path2: String): String = path1.removeSuffix("/") + "/" + path2.removePrefix("/")

    /** Current workers take a JSON body; older ones only read form bodies and fail on JSON with a 5xx. */
    private suspend fun postIndex(url: HttpUrl, headers: Headers, request: IndexRequest): Response {
        if (url.host !in formHosts) {
            val response = client.post(url, headers, request.toJsonRequestBody(), ensureSuccess = false)
            if (response.code < 500) {
                if (!response.isSuccessful) {
                    response.close()
                    throw Exception("HTTP error ${response.code}")
                }
                return response
            }
            response.close()
        }
        return client.post(url, headers, request.toFormBody()).also { formHosts.add(url.host) }
    }

    private fun String.isJson(): Boolean = trimStart().startsWith("{")

    // Older workers obfuscate their responses, current ones answer plain JSON
    private fun String.decodeIndex(): String = if (isJson()) this else decrypt()

    private fun String.decrypt(): String = Base64.decode(this.reversed().substring(24, this.length - 20), Base64.DEFAULT).toString(Charsets.UTF_8)

    private fun String.addSuffix(suffix: String): String = if (this.endsWith(suffix)) {
        this
    } else {
        this.plus(suffix)
    }

    private fun String.trimInfo(): String {
        var newString = this.replaceFirst("""^\[[\w-]+\] ?""".toRegex(), "")
        val regex = """( ?\[[\s\w-]+\]| ?\([\s\w-]+\))(\.mkv|\.mp4|\.avi)?${'$'}""".toRegex()

        while (regex.containsMatchIn(newString)) {
            newString = regex.replace(newString) { matchResult ->
                matchResult.groups[2]?.value ?: ""
            }
        }

        return newString.trim()
    }

    private fun String.asReferer(): String = URLEncoder.encode(
        this.toHttpUrl().let {
            "https://${it.host}${it.encodedPath}"
        },
        "UTF-8",
    )

    private fun String.removeName(): String = Regex("""^(\[[^\[\];]+\])""").replace(this, "")

    private fun parsePage(response: Response, url: String, tokenKey: String): AnimesPage {
        val referer = response.request.header("Referer")
        val parsed = response.parseAs<ResponseData> { it.decodeIndex() }
        val animeList = mutableListOf<SAnime>()
        val isSearch = url.endsWith(":search")

        parsed.data.files.forEach { item ->
            // The worker can't find the path of a search hit outside its drives
            if (isSearch && item.rootIdx == OUTSIDE_ROOTS) return@forEach
            if (item.mimeType.endsWith("folder")) {
                animeList.add(
                    SAnime.create().apply {
                        title = if (preferences.trimAnimeName) item.name.trimInfo() else item.name
                        thumbnail_url = ""
                        this.url = if (isSearch) {
                            LinkData(
                                "search",
                                IdUrl(
                                    item.id,
                                    url.substringBeforeLast("search"),
                                    referer!!,
                                    "multi",
                                ).toJsonString(),
                            ).toJsonString()
                        } else {
                            LinkData(
                                "multi",
                                joinUrl(URL_REGEX.matchEntire(url)!!.groups["url"]!!.value, item.name).addSuffix("/"),
                                fragment = url.toHttpUrl().encodedFragment,
                            ).toJsonString()
                        }
                    },
                )
            }
            if (
                item.mimeType.startsWith("video/") &&
                !(preferences.ignoreFolder && isSearch)
            ) {
                animeList.add(
                    SAnime.create().apply {
                        title = if (preferences.trimAnimeName) item.name.trimInfo() else item.name
                        thumbnail_url = ""
                        this.url = if (isSearch) {
                            LinkData(
                                "search",
                                IdUrl(
                                    item.id,
                                    url.substringBeforeLast("search"),
                                    referer!!,
                                    "single",
                                ).toJsonString(),
                                item.size?.toLongOrNull()?.formatBytes(),
                            ).toJsonString()
                        } else {
                            LinkData(
                                "single",
                                joinUrl(URL_REGEX.matchEntire(url)!!.groups["url"]!!.value, item.name),
                                item.size?.toLongOrNull()?.formatBytes(),
                                fragment = url.toHttpUrl().encodedFragment,
                            ).toJsonString()
                        }
                    },
                )
            }
        }

        parsed.nextPageToken?.let { pageTokens[tokenKey] = it } ?: pageTokens.remove(tokenKey)

        return AnimesPage(animeList, parsed.nextPageToken != null)
    }

    private fun isUrl(text: String) = URL_REGEX matches text

    /*
     * Stolen from the MangaDex manga extension
     *
     * This will likely need to be removed or revisited when the app migrates the
     * extension preferences screen to Compose.
     */
    private fun setupEditTextUrlValidator(editText: EditText) {
        editText.addTextChangedListener(
            object : TextWatcher {

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    // Do nothing.
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    // Do nothing.
                }

                override fun afterTextChanged(editable: Editable?) {
                    requireNotNull(editable)

                    val text = editable.toString()

                    val isValid = text.isBlank() || text
                        .split(",")
                        .map(String::trim)
                        .all(::isUrl)

                    editText.error = if (!isValid) "${text.split(",").first { !isUrl(it) }} is not a valid url" else null
                    editText.rootView.findViewById<Button>(android.R.id.button1)
                        ?.isEnabled = editText.error == null
                }
            },
        )
    }

    companion object {
        private const val DOMAIN_PREF_KEY = "domain_list"
        private const val DOMAIN_PREF_DEFAULT = ""

        private const val SEARCH_FOLDER_IGNORE_KEY = "ignore_non_folder"
        private const val SEARCH_FOLDER_IGNORE_DEFAULT = true

        private const val TRIM_EPISODE_NAME_KEY = "trim_episode_name"
        private const val TRIM_EPISODE_NAME_DEFAULT = true

        private const val TRIM_ANIME_NAME_KEY = "trim_anime_name"
        private const val TRIM_ANIME_NAME_DEFAULT = true

        private const val OUTSIDE_ROOTS = -2

        private val SEASON_INFO_REGEX = Regex("""(\([\s\w-]+\))(?: ?\[[\s\w-]+\])?${'$'}""")

        private val URL_REGEX = Regex("""(?<name>\[[^\[\];]+\])?(?<url>https(?:[^,#]+))(?<depth>#\d+(?<range>,\d+,\d+)?)?${'$'}""")
    }

    private val SharedPreferences.domainList
        get() = getString(DOMAIN_PREF_KEY, DOMAIN_PREF_DEFAULT)!!

    private val SharedPreferences.ignoreFolder
        get() = getBoolean(SEARCH_FOLDER_IGNORE_KEY, SEARCH_FOLDER_IGNORE_DEFAULT)

    private val SharedPreferences.trimEpisodeName
        get() = getBoolean(TRIM_EPISODE_NAME_KEY, TRIM_EPISODE_NAME_DEFAULT)

    private val SharedPreferences.trimAnimeName
        get() = getBoolean(TRIM_ANIME_NAME_KEY, TRIM_ANIME_NAME_DEFAULT)

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = DOMAIN_PREF_KEY
            title = "Enter drive paths to be shown in extension"
            summary = """Enter drive paths to be shown in extension
                |Enter as comma separated list
            """.trimMargin()
            this.setDefaultValue(DOMAIN_PREF_DEFAULT)
            dialogTitle = "Path list"
            dialogMessage = """Separate paths with a comma. For password protected sites,
                |format as: "https://username:password@example.worker.dev/0:/"
                |- (optional) Add [] before url to customize name. For example: [drive 5]https://site.workers.dev/0:
                |- (optional) add #<integer> to limit the depth of recursion when loading episodes, defaults is 2. For example: https://site.workers.dev/0:#5
                |- (optional) add #depth,start,stop (all integers) to specify range when loading episodes. Only works if depth is 1. For example: https://site.workers.dev/0:#1,2,6
            """.trimMargin()

            setOnBindEditTextListener(::setupEditTextUrlValidator)

            setOnPreferenceChangeListener { _, newValue ->
                try {
                    val res = preferences.edit().putString(DOMAIN_PREF_KEY, newValue as String).commit()
                    res
                } catch (e: java.lang.Exception) {
                    e.printStackTrace()
                    false
                }
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SEARCH_FOLDER_IGNORE_KEY
            title = "Only include folders on search"
            setDefaultValue(SEARCH_FOLDER_IGNORE_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = TRIM_EPISODE_NAME_KEY
            title = "Trim info from episode name"
            setDefaultValue(TRIM_EPISODE_NAME_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = TRIM_ANIME_NAME_KEY
            title = "Trim info from anime name"
            setDefaultValue(TRIM_ANIME_NAME_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)
    }
}
