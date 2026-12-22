package eu.kanade.tachiyomi.animeextension.en.superstream

import android.text.InputType
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.Source
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.parseAs
import keiyoushi.utils.toHex
import keiyoushi.utils.toJsonString
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

@keiyoushi.annotation.Source
abstract class SuperStream : Source() {

    override val supportsLatest = true

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .addCookie({ FEBBOX_DOMAIN }) { tokenCookies() }
            .addCookie({ FEBCLOUD_DOMAIN }) { tokenCookies() }
            .build()
    }

    private val febHeaders: Headers by lazy {
        headersBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .set("Referer", "$FEBCLOUD_URL/")
            .build()
    }

    private val videoHeaders: Headers by lazy {
        headersBuilder()
            .set("Referer", "$FEBBOX_URL/")
            .build()
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val rows = homeRows(page)
        // The first row is a featured banner that repeats on every page
        val animes = rows.drop(1).flatMap { it.list }.mapNotNull { it.toSAnime() }.distinctBy { it.url }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val animes = homeRows(page)
            .filter { it.type == "newupload" || it.type == "newupdate" }
            .flatMap { it.list }
            .mapNotNull { it.toSAnime() }
            .distinctBy { it.url }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    private suspend fun homeRows(page: Int): List<HomeRow> = query<List<HomeRow>>(
        "module" to "Home_list_type_v2",
        "page" to page.toString(),
        "type" to "all",
        "pagelimit" to PAGE_LIMIT.toString(),
    ) ?: emptyList()

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val animes = query<List<ListItem>>(
            "module" to "Search3",
            "page" to page.toString(),
            "type" to "all",
            "keyword" to query,
            "pagelimit" to PAGE_LIMIT.toString(),
        ).orEmpty().mapNotNull { it.toSAnime() }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$FEBBOX_URL/"

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val data = anime.url.parseAs<LoadData>()
        val isMovie = data.type == TYPE_MOVIE
        return detail(data.id, isMovie).toSAnime(isMovie)
    }

    private suspend fun detail(id: Int, isMovie: Boolean): Detail = if (isMovie) {
        query<Detail>("module" to "Movie_detail", "mid" to id.toString(), "uid" to "", "oss" to "", "group" to "")
    } else {
        query<Detail>("module" to "TV_detail_1", "display_all" to "1", "tid" to id.toString())
    } ?: throw Exception("No details found")

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val data = anime.url.parseAs<LoadData>()
        if (data.type == TYPE_MOVIE) {
            return listOf(
                SEpisode.create().apply {
                    url = LinkData(data.id, TYPE_MOVIE, 0, 1).toJsonString()
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        return detail(data.id, false).season.flatMap { season ->
            query<List<EpisodeDto>>(
                "module" to "TV_episode",
                "display_all" to "1",
                "season" to season.toString(),
                "year" to "0",
                "tid" to data.id.toString(),
            ).orEmpty()
                .filter { it.sourceFile == 1 }
                .map { it.toSEpisode(data.id) }
        }.reversed()
    }

    // ============================ Hosters/Video ===========================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val data = episode.url.parseAs<LinkData>()
        val shareKey = shareKey(data.id, data.type)

        val root = fileList(shareKey)
        val files = if (data.type == TYPE_MOVIE) {
            root.filter { it.isDir == 0 }
        } else {
            val season = data.season ?: throw Exception("No season number")
            val episodeNumber = data.episode ?: throw Exception("No episode number")
            val folder = root.firstOrNull { it.isDir == 1 && it.fileName.equals("season $season", ignoreCase = true) }
            val candidates = folder?.let { fileList(shareKey, it.fid) } ?: root
            val pattern = Regex("""(?:^|[^0-9])s0*$season\s*e0*$episodeNumber(?:[^0-9]|$)""", RegexOption.IGNORE_CASE)
            candidates.filter { it.isDir == 0 && pattern.containsMatchIn(it.fileName) }
        }

        return files.map { file ->
            Hoster(
                hosterName = listOfNotNull(file.fileName, file.fileSize?.let { "[$it]" }).joinToString(" "),
                internalData = "${file.fid}|$shareKey",
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        if (preferences.getString(PREF_TOKEN_KEY, "").isNullOrBlank()) {
            throw Exception("Add your FebBox token in the extension settings")
        }
        val (fid, shareKey) = hoster.internalData.split("|", limit = 2)
        val response = client.get("$FEBCLOUD_URL/console/video_quality_list?fid=$fid&share_key=$shareKey", febHeaders)
        if (response.header("Content-Type")?.contains("html") == true) {
            response.close()
            throw Exception("FebBox token is invalid or expired")
        }
        val html = response.parseAs<QualityListResponse>().html ?: return emptyList()
        return Jsoup.parseBodyFragment(html).select("div.file_quality[data-url]").mapNotNull { div ->
            val url = div.attr("data-url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val quality = div.attr("data-quality")
            Video(
                videoUrl = url,
                videoTitle = quality.ifBlank { "Video" },
                resolution = QUALITY_REGEX.find(quality)?.groupValues?.get(1)?.toIntOrNull(),
                headers = videoHeaders,
            )
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: if (it.videoTitle.equals("ORG", true)) Int.MAX_VALUE else 0 },
        )
    }

    // ============================== FebBox ================================

    private suspend fun shareKey(id: Int, type: Int): String {
        val link = client.get("$FEBCLOUD_URL/mbp/to_share_page?box_type=$type&mid=$id&json=1", febHeaders)
            .parseAs<ShareResponse>().data?.shareLink
            ?: throw Exception("No FebBox share for this title")
        return link.toHttpUrl().pathSegments.last { it.isNotEmpty() }
    }

    private suspend fun fileList(shareKey: String, parentId: Long? = null): List<FebFile> {
        if (parentId == null) {
            return fileListPage("$FEBCLOUD_URL/file/file_share_list?share_key=$shareKey")
        }
        val seen = mutableSetOf<Long>()
        val files = mutableListOf<FebFile>()
        for (page in 1..MAX_FILE_PAGES) {
            val pageFiles = fileListPage("$FEBCLOUD_URL/file/file_share_list?share_key=$shareKey&parent_id=$parentId&page=$page")
            val newFiles = pageFiles.filter { seen.add(it.fid) }
            if (newFiles.isEmpty()) break
            files += newFiles
        }
        return files
    }

    private suspend fun fileListPage(url: String): List<FebFile> {
        val response = client.get(url, febHeaders).parseAs<FileListResponse>()
        if (response.code != 1) throw Exception(response.msg ?: "FebBox error")
        return response.data?.fileList.orEmpty()
    }

    private fun tokenCookies(): List<Pair<String, String>> {
        val token = preferences.getString(PREF_TOKEN_KEY, "")!!.trim()
            .substringAfter("ui=").substringBefore(";").trim()
        return if (token.isEmpty()) emptyList() else listOf("ui" to token)
    }

    // ============================ ShowBox API =============================

    private suspend inline fun <reified T> query(vararg params: Pair<String, String>): T? {
        val payload = mapOf(
            "childmode" to if (preferences.getBoolean(PREF_HIDE_NSFW_KEY, PREF_HIDE_NSFW_DEFAULT)) "1" else "0",
            "app_version" to APP_VERSION,
            "appid" to APP_ID,
            "channel" to "Website",
            "lang" to "en",
            "expired_date" to (System.currentTimeMillis() / 1000 + 12 * 60 * 60).toString(),
            "platform" to "android",
        ) + params

        val encrypted = encrypt(payload.toJsonString())
        val appKeyHash = md5(APP_KEY)
        val body = mapOf(
            "app_key" to appKeyHash,
            "verify" to md5(appKeyHash + API_KEY + encrypted),
            "encrypt_data" to encrypted,
        ).toJsonString()

        val form = FormBody.Builder()
            .add("data", Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP))
            .add("appid", "27")
            .add("platform", "android")
            .add("version", APP_VERSION_CODE)
            .add("medium", "Website")
            .add("token", randomToken())
            .build()

        val result = client.post(API_URL, form).parseAs<ApiResponse<T>>()
        if (result.code != 1) throw Exception(result.msg ?: "SuperStream API error")
        return result.data
    }

    private fun encrypt(plain: String): String {
        val key = API_KEY.toByteArray().copyOf(24)
        val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DESede"), IvParameterSpec(API_IV.toByteArray()))
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun md5(input: String): String = MessageDigest.getInstance("MD5").digest(input.toByteArray()).toHex()

    private fun randomToken(): String = (1..32).joinToString("") { HEX_CHARS[Random.nextInt(HEX_CHARS.length)].toString() }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val tokenSummary: (String) -> String = {
            if (it.isBlank()) {
                "Your FebBox \"ui\" cookie. Log in at febbox.com in a browser and copy the value of the \"ui\" cookie. Needed to play videos."
            } else {
                "•".repeat(minOf(it.length, 24))
            }
        }
        screen.addEditTextPreference(
            key = PREF_TOKEN_KEY,
            default = "",
            title = "FebBox token",
            summary = tokenSummary(preferences.getString(PREF_TOKEN_KEY, "")!!),
            getSummary = tokenSummary,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("Original", "4K", "1080p", "720p", "480p", "360p"),
            entryValues = listOf("ORG", "4K", "1080", "720", "480", "360"),
        )

        screen.addSwitchPreference(
            key = PREF_HIDE_NSFW_KEY,
            default = PREF_HIDE_NSFW_DEFAULT,
            title = "Hide NSFW content",
            summary = "Hide adult titles from the catalog",
        )
    }

    companion object {
        private const val API_URL = "https://showboxapissl.stsoso.com/api/api_client/"
        private const val API_KEY = "123d6cedf626dy54233aa1w6"
        private const val API_IV = "wEiphTn!"
        private const val APP_KEY = "moviebox"
        private const val APP_ID = "com.tdo.showbox"
        private const val APP_VERSION = "11.7"
        private const val APP_VERSION_CODE = "131"
        private const val HEX_CHARS = "0123456789abcdef"

        private const val FEBBOX_DOMAIN = "febbox.com"
        private const val FEBCLOUD_DOMAIN = "febcloud.com"
        private const val FEBBOX_URL = "https://www.febbox.com"
        private const val FEBCLOUD_URL = "https://www.febcloud.com"

        private const val PAGE_LIMIT = 20
        private const val MAX_FILE_PAGES = 20
        private val QUALITY_REGEX = Regex("""(\d{3,4})""")

        private const val PREF_TOKEN_KEY = "febbox_token"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_HIDE_NSFW_KEY = "pref_hide_nsfw"
        private const val PREF_HIDE_NSFW_DEFAULT = true
    }
}
