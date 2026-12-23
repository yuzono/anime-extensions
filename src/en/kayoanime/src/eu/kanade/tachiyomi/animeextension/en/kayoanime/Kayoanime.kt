package eu.kanade.tachiyomi.animeextension.en.kayoanime

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.formatBytes
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.string
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.security.MessageDigest

@Source
abstract class Kayoanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(categoryUrl(POPULAR_CATEGORY, page), page)

    // =============================== Latest ===============================

    // Listings only sort by publish date; the REST API can sort by the last update
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = "$baseUrl/wp-json/wp/v2/posts".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", "20")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("orderby", "modified")
            .addQueryParameter("_embed", "wp:featuredmedia")
            .addQueryParameter("_fields", "link,title,_links,_embedded")
            .build()
        return client.get(url).use { response ->
            val totalPages = response.headers["X-WP-TotalPages"]?.toIntOrNull() ?: 0
            val animes = response.parseAs<List<PostDto>>().map { it.toSAnime(::cleanTitle) }
            AnimesPage(animes, page < totalPages)
        }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            baseUrl.toHttpUrl().newBuilder().apply {
                if (page > 1) addPathSegments("page/$page/")
                addQueryParameter("s", query.trim())
            }.build()
        } else {
            val filterList = filters.ifEmpty { getFilterList() }
            val genre = filterList.firstInstance<GenreFilter>().toUriPart()
            val subPage = filterList.firstInstance<SubPageFilter>().toUriPart()
            categoryUrl(genre.ifEmpty { subPage }.ifEmpty { POPULAR_CATEGORY }, page)
        }
        return getListing(url, page)
    }

    private fun categoryUrl(category: String, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments("category/$category/")
        .apply { if (page > 1) addPathSegments("page/$page/") }
        .build()

    private suspend fun getListing(url: HttpUrl, page: Int): AnimesPage = client.get(url, ensureSuccess = false).use { response ->
        // A page past the last one is a 404
        if (response.code == 404) return AnimesPage(emptyList(), false)
        if (!response.isSuccessful) throw Exception("HTTP error ${response.code}")

        val document = response.asJsoup()
        val animes = document.select("ul#posts-container > li.post-item").map(::animeFromElement)
        val lastPage = document.selectFirst("#load-more-archives")?.attr("data-max")?.toIntOrNull() ?: 0
        AnimesPage(animes, page < lastPage)
    }

    private fun animeFromElement(element: Element): SAnime = SAnime.create().apply {
        val link = element.selectFirst("h2.post-title > a")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = cleanTitle(link.text())
        // Images are lazy-loaded: src is a placeholder until data-src is swapped in
        thumbnail_url = element.selectFirst("img")?.let { img ->
            img.absUrl("data-src").ifEmpty { img.absUrl("src") }.takeUnless { it.startsWith("data:") }
        }
    }

    private fun cleanTitle(title: String) = title.substringBefore(" | Episode").substringBefore(" Episode")

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
        AnimeFilter.Header("Genre takes priority over Sub-page"),
        SubPageFilter(),
        GenreFilter(),
    )

    private class SubPageFilter :
        UriPartFilter(
            "Sub-page",
            arrayOf(
                Pair("<select>", ""),
                Pair("Anime Series", "anime-series"),
                Pair("Anime Movie", "anime-movie"),
                Pair("Ongoing Anime", "ongoing-anime"),
                Pair("Chinese Anime", "chinese-anime"),
            ),
        )

    private class GenreFilter :
        UriPartFilter(
            "Genres",
            arrayOf(
                Pair("<select>", ""),
                Pair("Action", "action"),
                Pair("Adventure", "adventure"),
                Pair("Comedy", "comedy"),
                Pair("Demons", "demons"),
                Pair("Drama", "drama"),
                Pair("Fantasy", "fantasy"),
                Pair("Horror", "horror"),
                Pair("Magic", "magic"),
                Pair("Martial Arts", "martial-arts"),
                Pair("Mecha", "mecha"),
                Pair("Military", "military"),
                Pair("Music", "music"),
                Pair("Mystery", "mystery"),
                Pair("Psychological", "psychological"),
                Pair("Romance", "romance"),
                Pair("School", "school"),
                Pair("Sci-Fi", "sci-fi"),
                Pair("Shounen", "shounen"),
                Pair("Slice of Life", "slice-of-life"),
                Pair("Space", "space"),
                Pair("Sports", "sports"),
                Pair("Super Power", "super-power"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime)).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        val content = document.selectFirst("div.entry-content")
        val info = content?.selectFirst("div.toggle:has(h3.toggle-head:contains(Information))")
        val infoItems = info?.select("div.toggle-content li").orEmpty().map { it.text() }
        fun infoValue(key: String) = infoItems.firstOrNull { "$key:" in it }?.substringAfter("$key:")?.trim()?.ifEmpty { null }

        title = cleanTitle(document.selectFirst("h1.entry-title")!!.text())
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        status = parseStatus(infoValue("Status"))
        author = infoValue("Studios")
        genre = listOfNotNull(infoValue("Genres"), infoValue("Themes")).joinToString().ifEmpty {
            document.select("div.entry-header a.post-cat").map { it.text() }
                .filterNot { it in SUB_PAGE_NAMES }
                .joinToString()
        }.ifEmpty { null }

        // Older posts put a synopsis in a toggle before the information one
        val synopsis = content?.select("div.toggle")
            ?.takeWhile { it != info }
            ?.filter { it.selectFirst("a[href], iframe") == null }
            ?.joinToString("\n\n") { it.selectFirst("div.toggle-content")!!.text() }
        val intro = content?.select("> p")?.joinToString("\n\n") { it.text() }
        description = listOfNotNull(synopsis, intro, infoItems.joinToString("\n"))
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }

    private fun parseStatus(status: String?): Int = when (status) {
        "Currently Airing" -> SAnime.ONGOING
        "Finished Airing" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================

    private suspend fun episodesParse(document: Document): List<SEpisode> {
        val toggles = document.select("div.entry-content div.toggle:not(:has(h3.toggle-head:contains(Information)))")

        val links = toggles.flatMap { toggle ->
            val heading = toggle.headingText()
            toggle.select("div.toggle-content a[href]")
                .filterNot { it.text().contains("Google Group", true) }
                .map { FolderLink(it.absUrl("href"), "$heading ${it.text()}".trim()) }
        }.distinctBy { it.url }

        var privateFolders = 0
        var failure: Exception? = null
        val downloads = links.flatMap { link ->
            val url = link.url.toHttpUrlOrNull() ?: return@flatMap emptyList()
            // One dead server or folder shouldn't hide the episodes of the others
            try {
                val target = if (url.host == "tinyurl.com") resolveRedirect(link.url)?.toHttpUrlOrNull() else url
                when {
                    target == null -> emptyList()
                    target.host == "drive.google.com" && target.folderId != null -> {
                        val result = getDriveFolderEpisodes(target.folderId!!, link.path)
                        privateFolders += result.privateFolders
                        result.episodes
                    }
                    target.host == "drive.google.com" && target.pathSegments.getOrNull(1) == "d" -> listOf(
                        SEpisode.create().apply {
                            name = link.path
                            this.url = "https://drive.google.com/uc?id=${target.pathSegments[2]}"
                            episode_number = 1F
                        },
                    )
                    target.host.endsWith("workers.dev") -> {
                        val indexUrl = target.newBuilder().query(null).build().toString()
                        DriveIndexExtractor(client, headers).getEpisodesFromIndex(indexUrl, link.path, preferences.trimEpisodeName)
                    }
                    else -> emptyList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = failure ?: e
                emptyList()
            }
        }

        if (downloads.isEmpty()) {
            if (privateFolders > 0) {
                throw Exception("Episodes are in a private Google Drive: log in to Google in WebView and join the site's Google Group")
            }
            failure?.let { throw it }
        }

        return downloads.reversed()
    }

    private val HttpUrl.folderId: String?
        get() = pathSegments.indexOf("folders").takeIf { it >= 0 }?.let { pathSegments.getOrNull(it + 1) }?.ifEmpty { null }

    private class FolderLink(val url: String, val path: String)

    private fun Element.headingText(): String = selectFirst("h3")?.text()
        ?.substringBefore("480p")?.substringBefore("720p")?.substringBefore("1080p")
        ?.replace("Download The Anime From Drive", "", true)
        ?.trim()
        .orEmpty()

    private suspend fun resolveRedirect(url: String): String? = noRedirectClient.get(url, headers, ensureSuccess = false).use {
        it.header("Location")
    }

    // ============================ Google Drive ============================

    private class FolderResult(val episodes: List<SEpisode>, val privateFolders: Int)

    private suspend fun getDriveFolderEpisodes(folderId: String, path: String): FolderResult {
        val episodes = mutableListOf<SEpisode>()
        var privateFolders = 0

        suspend fun traverse(folderId: String, path: String, depth: Int) {
            if (depth == MAX_RECURSION_DEPTH) return

            val driveHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .build()
            val response = client.get("https://drive.google.com/drive/folders/$folderId", driveHeaders, ensureSuccess = false)
            // Google localizes the 404 page title, so check the status code instead
            if (response.code == 404) return response.close()
            if (!response.isSuccessful) {
                response.close()
                throw Exception("Google Drive error ${response.code}")
            }
            val document = response.asJsoup()

            val items = if (sapisid.isNotEmpty()) {
                runCatching { listFolderFromApi(document, folderId) }.getOrNull() ?: listFolderFromPage(document)
            } else {
                listFolderFromPage(document)
            }
            if (items == null) {
                // Private folders show a sign-in page instead of the file list
                privateFolders++
                return
            }

            items.forEachIndexed { index, item ->
                if (item.mimeType.startsWith("video")) {
                    val size = item.fileSize?.toLongOrNull()?.formatBytes().orEmpty()
                    val trimmed = item.title.trimInfo()
                    episodes.add(
                        SEpisode.create().apply {
                            name = if (preferences.trimEpisodeName) trimmed else item.title
                            url = "https://drive.google.com/uc?id=${item.id}"
                            episode_number = ITEM_NUMBER_REGEX.find(trimmed)?.groupValues?.get(1)?.toFloatOrNull() ?: (index + 1).toFloat()
                            scanlator = "$size • /${path.trimInfo()}"
                        },
                    )
                }
                if (item.mimeType.endsWith(".folder")) {
                    traverse(item.id, "$path/${item.title}", depth + 1)
                }
            }
        }

        traverse(folderId, path, 0)
        return FolderResult(episodes, privateFolders)
    }

    /**
     * A public folder's page embeds its file list in `window['_DRIVE_ivd']`, a JavaScript string
     * holding a JSON array: one array per file, with its id, title, MIME type and size.
     */
    private fun listFolderFromPage(document: Document): List<GDriveItem>? {
        val script = document.selectFirst("script:containsData(_DRIVE_ivd)")?.data() ?: return null
        val literal = script.substringAfter("_DRIVE_ivd'] = '").substringBefore("';")
        val root = literal.unescapeJsString().parseAs<JsonElement>()
        val files = root.jsonArray[0] as? JsonArray ?: return emptyList()
        return files.map { element ->
            val file = element.jsonArray
            GDriveItem(
                id = file[0].string,
                title = file[2].string,
                mimeType = file[3].string,
                fileSize = file.getOrNull(13)?.stringOrNull,
            )
        }
    }

    private fun String.unescapeJsString(): String = buildString {
        var i = 0
        val source = this@unescapeJsString
        while (i < source.length) {
            val c = source[i]
            if (c != '\\' || i + 1 >= source.length) {
                append(c)
                i++
                continue
            }
            when (val next = source[i + 1]) {
                'x' -> {
                    append(source.substring(i + 2, i + 4).toInt(16).toChar())
                    i += 4
                }
                'u' -> {
                    append(source.substring(i + 2, i + 6).toInt(16).toChar())
                    i += 6
                }
                'n' -> {
                    append('\n')
                    i += 2
                }
                else -> {
                    append(next)
                    i += 2
                }
            }
        }
    }

    private val sapisid: String
        get() = client.cookieJar.loadForRequest(DRIVE_URL).firstOrNull {
            it.name == "SAPISID" || it.name == "__Secure-3PAPISID"
        }?.value.orEmpty()

    // Lists a folder through Drive's own API, which needs a signed-in account but also lists private folders.
    // Lots of code borrowed from https://github.com/yt-dlp/yt-dlp/blob/master/yt_dlp/extractor/googledrive.py under the `GoogleDriveFolderIE` class
    private suspend fun listFolderFromApi(document: Document, folderId: String): List<GDriveItem> {
        val keyScript = document.select("script").first { KEY_REGEX.containsMatchIn(it.data()) }.data()
        val key = KEY_REGEX.find(keyScript)!!.groupValues[1]
        val driveVersion = VERSION_REGEX.find(keyScript)?.groupValues?.get(1).orEmpty()

        val items = mutableListOf<GDriveItem>()
        var pageToken: String? = ""
        while (pageToken != null) {
            val requestUrl = "/drive/v2internal/files?openDrive=false&reason=102&syncType=0&errorRecovery=false&q=trashed%20%3D%20false%20and%20'$folderId'%20in%20parents&fields=kind%2CnextPageToken%2Citems(kind%2CmodifiedDate%2ChasVisitorPermissions%2CcontainsUnsubscribedChildren%2CmodifiedByMeDate%2ClastViewedByMeDate%2CalternateLink%2CfileSize%2Cowners(kind%2CpermissionId%2CemailAddressFromAccount%2Cdomain%2Cid)%2ClastModifyingUser(kind%2CpermissionId%2CemailAddressFromAccount%2Cid)%2CcustomerId%2CancestorHasAugmentedPermissions%2ChasThumbnail%2CthumbnailVersion%2Ctitle%2Cid%2CresourceKey%2CabuseIsAppealable%2CabuseNoticeReason%2Cshared%2CaccessRequestsCount%2CsharedWithMeDate%2CuserPermission(role)%2CexplicitlyTrashed%2CmimeType%2CquotaBytesUsed%2Ccopyable%2Csubscribed%2CfolderColor%2ChasChildFolders%2CfileExtension%2CprimarySyncParentId%2CsharingUser(kind%2CpermissionId%2CemailAddressFromAccount%2Cid)%2CflaggedForAbuse%2CfolderFeatures%2Cspaces%2CsourceAppId%2Crecency%2CrecencyReason%2Cversion%2CactionItems%2CteamDriveId%2ChasAugmentedPermissions%2CcreatedDate%2CprimaryDomainName%2CorganizationDisplayName%2CpassivelySubscribed%2CtrashingUser(kind%2CpermissionId%2CemailAddressFromAccount%2Cid)%2CtrashedDate%2Cparents(id)%2Ccapabilities(canMoveItemIntoTeamDrive%2CcanUntrash%2CcanMoveItemWithinTeamDrive%2CcanMoveItemOutOfTeamDrive%2CcanDeleteChildren%2CcanTrashChildren%2CcanRequestApproval%2CcanReadCategoryMetadata%2CcanEditCategoryMetadata%2CcanAddMyDriveParent%2CcanRemoveMyDriveParent%2CcanShareChildFiles%2CcanShareChildFolders%2CcanRead%2CcanMoveItemWithinDrive%2CcanMoveChildrenWithinDrive%2CcanAddFolderFromAnotherDrive%2CcanChangeSecurityUpdateEnabled%2CcanBlockOwner%2CcanReportSpamOrAbuse%2CcanCopy%2CcanDownload%2CcanEdit%2CcanAddChildren%2CcanDelete%2CcanRemoveChildren%2CcanShare%2CcanTrash%2CcanRename%2CcanReadTeamDrive%2CcanMoveTeamDriveItem)%2CcontentRestrictions(readOnly)%2CapprovalMetadata(approvalVersion%2CapprovalSummaries%2ChasIncomingApproval)%2CshortcutDetails(targetId%2CtargetMimeType%2CtargetLookupStatus%2CtargetFile%2CcanRequestAccessToTarget)%2CspamMetadata(markedAsSpamDate%2CinSpamView)%2Clabels(starred%2Ctrashed%2Crestricted%2Cviewed))%2CincompleteSearch&appDataFilter=NO_APP_DATA&spaces=drive&pageToken=$pageToken&maxResults=100&supportsTeamDrives=true&includeItemsFromAllDrives=true&corpora=default&orderBy=folder%2Ctitle_natural%20asc&retryCount=0&key=$key HTTP/1.1"
            val body = """--$BOUNDARY
                |content-type: application/http
                |content-transfer-encoding: binary
                |
                |GET $requestUrl
                |X-Goog-Drive-Client-Version: $driveVersion
                |authorization: ${generateSapisidhashHeader(sapisid)}
                |x-goog-authuser: 0
                |
                |--$BOUNDARY--
            """.trimMargin("|").toRequestBody("multipart/mixed; boundary=\"$BOUNDARY\"".toMediaType())

            val postUrl = buildString {
                append("https://clients6.google.com/batch/drive/v2internal")
                append("?${'$'}ct=multipart/mixed; boundary=\"$BOUNDARY\"")
                append("&key=$key")
            }
            val postHeaders = headers.newBuilder()
                .set("Content-Type", "text/plain; charset=UTF-8")
                .set("Origin", "https://drive.google.com")
                .build()

            val parsed = client.post(postUrl, postHeaders, body).parseAs<GDrivePostResponse> {
                JSON_REGEX.find(it)!!.groupValues[1]
            }
            items += parsed.items ?: throw Exception("Failed to load items, please log in to google drive through webview")
            pageToken = parsed.nextPageToken
        }
        return items
    }

    // https://github.com/yt-dlp/yt-dlp/blob/8f0be90ecb3b8d862397177bb226f17b245ef933/yt_dlp/extractor/youtube.py#L573
    private fun generateSapisidhashHeader(sapisid: String, origin: String = "https://drive.google.com"): String {
        val timeNow = System.currentTimeMillis() / 1000
        // SAPISIDHASH algorithm from https://stackoverflow.com/a/32065323
        val sapisidhash = MessageDigest
            .getInstance("SHA-1")
            .digest("$timeNow $sapisid $origin".toByteArray())
            .toHex()
        return "SAPISIDHASH ${timeNow}_$sapisidhash"
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val host = episode.url.toHttpUrl().host
        val name = when {
            host == "drive.google.com" -> "Google Drive"
            host.endsWith("workers.dev") -> "Drive Index"
            else -> throw Exception("Unsupported url: ${episode.url}")
        }
        return listOf(Hoster(hosterUrl = episode.url, hosterName = name))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl.toHttpUrl()
        return when {
            url.host == "drive.google.com" -> withContext(Dispatchers.IO) {
                GoogleDriveExtractor(client, headers).videosFromUrl(url.queryParameter("id")!!)
            }
            url.host.endsWith("workers.dev") -> DriveIndexExtractor(client, headers).videosFromUrl(hoster.hosterUrl)
            else -> emptyList()
        }
    }

    // ============================== Settings ==============================

    private val SharedPreferences.trimEpisodeName: Boolean
        get() = getBoolean(TRIM_EPISODE_NAME_KEY, TRIM_EPISODE_NAME_DEFAULT)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = TRIM_EPISODE_NAME_KEY
            title = "Trim info from episode name"
            setDefaultValue(TRIM_EPISODE_NAME_DEFAULT)
        }.also(screen::addPreference)
    }

    companion object {
        private const val POPULAR_CATEGORY = "anime-series"
        private val SUB_PAGE_NAMES = setOf("Anime Series", "Anime Movie", "Ongoing Anime", "Chinese Anime")

        private val DRIVE_URL = "https://drive.google.com".toHttpUrl()

        private val ITEM_NUMBER_REGEX = """ - (?:S\d+E)?(\d+)""".toRegex()
        private val KEY_REGEX = """"(\w{39})"""".toRegex()
        private val VERSION_REGEX = """"([^"]+web-frontend[^"]+)"""".toRegex()
        private val JSON_REGEX = """(?:)\s*(\{(.+)\})\s*(?:)""".toRegex(RegexOption.DOT_MATCHES_ALL)
        private const val BOUNDARY = "=====vc17a3rwnndj====="

        private const val MAX_RECURSION_DEPTH = 2

        private const val TRIM_EPISODE_NAME_KEY = "trim_episode"
        private const val TRIM_EPISODE_NAME_DEFAULT = true
    }
}
