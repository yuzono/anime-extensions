package eu.kanade.tachiyomi.animeextension.zh.cycity

import android.util.Base64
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
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toHex
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Calendar

@Source
abstract class Cycity :
    AniSource(),
    ConfigurableAnimeSource {
    override val supportsLatest = true
    private val apiUrl = "$baseUrl/index.php/ds_api"
    private val preferences by getPreferencesLazy()

    companion object {
        val VIDEO_URL_REGEX = Regex("\\bplayer_aaaa[^<>]*\"url\": ?\"(.*?)\"[^<>]*\\}")
        val KEY_REGEX = Regex("now_(\\w+)")
        val URL_REGEX = Regex("\"url\": \"([^:]+?)\"")
        const val PARSE_URL = "https://player.cycanime.com/?url="
        const val POPULAR_PREF = "POPULAR_DISPLAY"
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = POPULAR_PREF
            title = "热门动画显示番剧周表"
            summary = "开启后，“热门”内容会显示当天应该更新的动画，但不一定更新"
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    /**
     * JavaScript implementation:
     *
     * function decrypt(src, key1, key2) {
     *     let prefix = new Array(key2.length);
     *     for (let i = 0; i < key2.length; i++) {
     *       prefix[key1[i]] = key2[i];
     *     }
     *     let a = CryptoJS.MD5(prefix.join("") + "YLwJVbXw77pk2eOrAnFdBo2c3mWkLtodMni2wk81GCnP94ZltW").toString(),
     *       key = CryptoJS.enc.Utf8.parse(a.substring(16)),
     *       iv = CryptoJS.enc.Utf8.parse(a.substring(0, 16)),
     *       dec = CryptoJS.AES.decrypt(src, key, {
     *         iv: iv,
     *         mode: CryptoJS.mode.CBC,
     *         padding: CryptoJS.pad.Pkcs7,
     *       });
     *     return dec.toString(CryptoJS.enc.Utf8);
     * }
     */
    private fun decrypt(url: String, k1: String, k2: String): String {
        val md5 = MessageDigest.getInstance("MD5")
        val prefix = CharArray(k2.length)
        k1.indices.forEach { prefix[k1[it] - '0'] = k2[it] }
        val txt = "${prefix.joinToString("")}YLwJVbXw77pk2eOrAnFdBo2c3mWkLtodMni2wk81GCnP94ZltW"
        val a = md5.digest(txt.toByteArray()).toHex()
        val ivBytes = a.take(16).toByteArray(Charsets.UTF_8)
        val keyBytes = a.substring(16).toByteArray(Charsets.UTF_8)
        return CryptoAES.decrypt(url, keyBytes, ivBytes)
    }

    // https://www.cycani.org/show/20/by/time/class/%E6%BC%AB%E7%94%BB%E6%94%B9/page/2/year/2024.html
    private fun vodListRequest(by: String, page: Int): Request {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("show/20/by/$by")
            .addPathSegments("page/$page.html")
        return POST(url.build().toString())
    }

    private fun vodListParse(response: Response) = response.asJsoup().let { doc ->
        val list = doc.select(".public-list-box").map {
            SAnime.create().apply {
                thumbnail_url = it.selectFirst("img")?.attr("data-src")
                it.selectFirst(".public-list-button a")!!.let { item ->
                    title = item.text()
                    setUrlWithoutDomain(item.absUrl("href"))
                }
            }
        }
        val tip = doc.selectFirst(".page-tip")?.text()
        val pages = tip?.substringAfter("当前")?.substringBefore("页")?.split("/")
        AnimesPage(list, pages != null && pages[0] != pages[1])
    }

    private fun weeklyScheduleRequest(): Request {
        val calendar = Calendar.getInstance()
        val weekday = when (calendar.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "一"
            Calendar.TUESDAY -> "二"
            Calendar.WEDNESDAY -> "三"
            Calendar.THURSDAY -> "四"
            Calendar.FRIDAY -> "五"
            Calendar.SATURDAY -> "六"
            Calendar.SUNDAY -> "日"
            else -> ""
        }
        val url = "$apiUrl/weekday".toHttpUrl().newBuilder()
        return POST(url.addQueryParameter("weekday", weekday).build().toString())
    }

    private fun weeklyScheduleParse(response: Response): AnimesPage {
        val data = response.parseAs<VodResponse>()
        return AnimesPage(data.list.map(VodInfo::toSAnime), false)
    }

    // Latest Updates ==============================================================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = vodListRequest("time", page)

    private fun latestParse(response: Response) = vodListParse(response)

    // Popular Anime ===============================================================================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request {
        val switch = preferences.getBoolean(POPULAR_PREF, false)
        return if (switch) weeklyScheduleRequest() else vodListRequest("hits", page)
    }

    private fun popularParse(response: Response): AnimesPage {
        if (response.header("Content-Type")?.startsWith("text/html") == true) {
            return vodListParse(response)
        }
        return weeklyScheduleParse(response)
    }

    // Search Anime ================================================================================

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("筛选条件（关键字搜索时无效）"),
        TypeFilter(),
        ClassFilter(),
        YearFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filters = filters.ifEmpty { getFilterList() }
        val url = baseUrl.toHttpUrl().newBuilder()
        if (query.isNotBlank()) {
            url.addPathSegments("search/wd/$query")
        } else {
            filters.filterIsInstance<TypeFilter>().firstOrNull()?.let {
                url.addPathSegments("show/$it")
            }
            filters.filterIsInstance<ClassFilter>().firstOrNull()?.let {
                val classFilter = it.toString()
                if (classFilter != "全部") url.addPathSegments("class/$classFilter")
            }
            filters.filterIsInstance<YearFilter>().firstOrNull()?.let {
                val year = it.toString()
                if (year != "全部") url.addPathSegments("year/$year")
            }
        }
        url.addPathSegments("page/$page.html")
        return GET(url.build())
    }

    private fun searchParse(response: Response): AnimesPage {
        if (response.request.url.pathSegments.contains("search")) {
            val document = response.asJsoup()
            document.selectFirst(".ft6")?.let { throw Exception("请在 WebView 中输入验证码") }
            val items = document.select(".search-list")
            val animeList = items.map { item ->
                SAnime.create().apply {
                    setUrlWithoutDomain(item.select(".detail-info > a").attr("href"))
                    item.selectFirst(".detail-pic img[data-src]")?.let {
                        title = it.attr("alt")
                        thumbnail_url = it.attr("data-src")
                    }
                }
            }
            val tip = document.selectFirst(".page-tip")?.text()
            val pages = tip?.substringAfter("当前")?.substringBefore("页")?.split("/")
            val hasNextPage = pages != null && pages.getOrNull(0) != pages.getOrNull(1)
            return AnimesPage(animeList, hasNextPage)
        }
        return vodListParse(response)
    }

    // Anime Details ===============================================================================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
            val document = response.asJsoup()
            return SAnimeUpdate(
                anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
                episodes = if (fetchEpisodes) episodesFromDocument(document) else episodes,
            )
        }
    }

    private fun detailsParse(document: Document) = document.let { doc ->
        val infos = doc.select(".slide-info")
        val remark = doc.select(".slide-info-remarks").first()?.text()
        SAnime.create().apply {
            title = doc.selectFirst(".slide-info-title")!!.text()
            author = infos.getOrNull(1)?.selectFirst("a")?.text()
            genre = infos.getOrNull(3)?.select("a")?.joinToString { it.text() }
            description = doc.selectFirst("#height_limit.text")?.text()
            status = when {
                remark?.contains("|") == true -> SAnime.ONGOING
                remark == "已完结" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    override fun getEpisodeUrl(episode: SEpisode) = baseUrl + episode.url

    private fun episodesFromDocument(document: Document) = document.let { doc ->
        val hosts = doc.select(".anthology-tab a").map {
            it.text().substringBefore(it.selectFirst("span")?.text() ?: "").trim()
        }
        doc.select(".anthology-list-play").mapIndexed { i, e ->
            e.select("a").map {
                SEpisode.create().apply {
                    setUrlWithoutDomain(it.absUrl("href"))
                    name = it.text()
                    scanlator = hosts.getOrNull(i)
                }
            }
        }.flatten().reversed()
    }

    // Video List ==================================================================================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(getEpisodeUrl(episode))).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response) = response.asJsoup().let {
        val origin = VIDEO_URL_REGEX.find(it.select(".player-left").html())!!.groups[1]!!.value
        val base64 = Base64.decode(origin, Base64.DEFAULT).toString(Charsets.UTF_8)
        listOf(Video(url = URLDecoder.decode(base64, "UTF-8"), quality = "默认", videoUrl = null))
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? {
        val url = client.newCall(urlRequest(video)).awaitSuccess().use(::urlParse)
        return video.copy(videoUrl = url, initialized = true)
    }

    private fun urlRequest(video: Video) = GET(PARSE_URL + video.videoUrl)

    private fun urlParse(response: Response): String {
        val body = response.body.string()
        val matches = KEY_REGEX.findAll(body).toList()
        check(matches.size == 2) { "视频URL解析失败！" }
        val url = URL_REGEX.find(body)!!.groups[1]!!.value
        return decrypt(url, matches[0].groups[1]!!.value, matches[1].groups[1]!!.value)
    }
}
