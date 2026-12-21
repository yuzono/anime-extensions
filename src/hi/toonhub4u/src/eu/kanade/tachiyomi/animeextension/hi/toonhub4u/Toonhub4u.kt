package eu.kanade.tachiyomi.animeextension.hi.toonhub4u

import android.app.Application
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8Integration
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.buzzheavierextractor.BuzzheavierExtractor
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy
import java.net.URLDecoder

@Source
abstract class Toonhub4u :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val m3u8Integration by lazy { M3u8Integration(client) }

    private fun buildPopularAnimeRequest(page: Int): Request = GET("$baseUrl/home/page/$page/", headers)

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildPopularAnimeRequest(page)).execute().use(::parsePopularAnime)
    }

    private fun parsePopularAnime(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = document.select("li.post-item").mapNotNull { element ->
            try {
                val titleEl = element.selectFirst("h2.post-title a") ?: return@mapNotNull null
                val titleText = titleEl.text().trim()
                val cleanTitle = titleText.substringBefore("[").trim()

                SAnime.create().apply {
                    title = cleanTitle
                    setUrlWithoutDomain(titleEl.attr("href"))

                    val img = element.selectFirst("a.post-thumb img")
                    thumbnail_url = img?.let {
                        it.attr("abs:data-src").ifBlank { null }
                            ?: it.attr("abs:data-lazy-src").ifBlank { null }
                            ?: it.attr("srcset").substringBefore(" ").ifBlank { null }
                            ?: it.attr("abs:src").ifBlank { null }
                    }
                }
            } catch (e: Exception) {
                null
            }
        }
        val hasNextPage = document.select("ul.pages-numbers li.the-next-page").isNotEmpty()
        return AnimesPage(animeList, hasNextPage)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchAnimeRequest(page, query, filters)).execute().use(::parsePopularAnime)
    }

    private fun buildSearchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = if (query.isNotBlank()) {
        GET("$baseUrl/page/$page/?s=$query", headers)
    } else {
        var path = ""
        for (filter in filters) {
            when (filter) {
                is CategoryFilter -> {
                    if (filter.state > 0) {
                        path = categoryPaths[filter.state]
                        break
                    }
                }

                is GenreFilter -> {
                    if (filter.state > 0) {
                        path = genrePaths[filter.state]
                        break
                    }
                }

                is LanguageFilter -> {
                    if (filter.state > 0) {
                        path = languagePaths[filter.state]
                        break
                    }
                }

                is QualityFilter -> {
                    if (filter.state > 0) {
                        path = qualityPaths[filter.state]
                        break
                    }
                }

                is OttFilter -> {
                    if (filter.state > 0) {
                        path = ottPaths[filter.state]
                        break
                    }
                }

                else -> {}
            }
        }
        if (path.isNotBlank()) {
            GET("$baseUrl/$path/page/$page/", headers)
        } else {
            GET("$baseUrl/page/$page/", headers)
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val document = client.newCall(GET(baseUrl + anime.url, headers)).execute().use { it.asJsoup() }
        val updatedAnime = if (fetchDetails) parseAnimeDetails(document) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodeList(document) else episodes
        SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseAnimeDetails(document: Document): SAnime = SAnime.create().apply {
        val titleText = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: document.selectFirst("h1.entry-title")?.text()
            ?: ""
        title = titleText.substringBefore("[").trim()

        description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: document.select(".entry-content p").firstOrNull()?.text()

        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content")
        val mainImg = document.selectFirst(".entry-content img")?.let {
            it.attr("abs:data-src").ifBlank { null } ?: it.attr("abs:src").ifBlank { null }
        }
        thumbnail_url = ogImg?.takeIf { it.isNotBlank() } ?: mainImg

        genre = document.select(".post-cats a").joinToString(", ") { it.text() }
        status = SAnime.COMPLETED
        initialized = true
    }

    private fun parseEpisodeList(document: Document): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()

        val entryContent = document.selectFirst(".entry-content") ?: return emptyList()
        val pTags = entryContent.select("p, h4, h3, h2")
        val hasEpisodes = pTags.any { HAS_EPISODE_REGEX.containsMatchIn(it.text()) }

        if (hasEpisodes) {
            var episodeCount = 1
            pTags.forEach { pTag ->
                val text = pTag.text().trim()
                val episodeMatch = EPISODE_NUMBER_REGEX.find(text)
                if (episodeMatch != null) {
                    val episodeNumber = episodeMatch.groupValues[1].toFloatOrNull() ?: episodeCount.toFloat()
                    val episodeLinks = mutableListOf<String>()

                    var nextSibling = pTag.nextElementSibling()
                    while (nextSibling != null && nextSibling.tagName() != "hr") {
                        nextSibling.select("a[href]").forEach { aTag ->
                            val href = aTag.attr("href")
                            if (href.contains("gdmirrorbot") || href.contains("iqsmartgames")) {
                                episodeLinks.add(href.replace("/file/", "/embed/"))
                            }
                        }
                        nextSibling = nextSibling.nextElementSibling()
                    }

                    if (episodeLinks.isNotEmpty()) {
                        episodes.add(
                            SEpisode.create().apply {
                                name = text
                                episode_number = episodeNumber
                                url = episodeLinks.joinToString(",")
                            },
                        )
                        episodeCount++
                    }
                }
            }
        } else {
            val movieLinks = entryContent.select("div.mks_toggle_content a[href], .entry-content p a[href]").mapNotNull { aTag ->
                val href = aTag.attr("href")
                when {
                    href.contains("gdmirrorbot") || href.contains("iqsmartgames") ->
                        href.replace("/file/", "/embed/")

                    href.contains("filemoon.sx") ->
                        href.replace("/d/", "/e/").substringBefore("/_")

                    href.contains("dood.") ->
                        href.replace("/d/", "/e/")

                    else -> null
                }
            }.distinct()

            if (movieLinks.isNotEmpty()) {
                episodes.add(
                    SEpisode.create().apply {
                        name = "Movie"
                        episode_number = 1f
                        url = movieLinks.joinToString(",")
                    },
                )
            }
        }

        return episodes.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val embedUrls = episode.url.split(",").filter { it.isNotBlank() }

        embedUrls.parallelCatchingFlatMap { embedUrl ->
            when {
                embedUrl.contains("filemoon.sx") -> {
                    return@parallelCatchingFlatMap listOf(Hoster(hosterName = "FileMoon", hosterUrl = "filemoon|$embedUrl"))
                }

                embedUrl.contains("dood.") -> {
                    return@parallelCatchingFlatMap listOf(Hoster(hosterName = "DoodStream", hosterUrl = "dood|$embedUrl"))
                }
            }

            val finalUrl = client.newCall(GET(embedUrl, headers)).execute().use {
                it.request.url.toString()
            }

            val sid = embedUrl.substringAfterLast("embed/").substringBefore("?").substringBefore("/")
            val hostUri = Uri.parse(finalUrl)
            val host = "${hostUri.scheme}://${hostUri.host}"

            val formBody = FormBody.Builder()
                .add("sid", sid)
                .build()

            val helperRequest = Request.Builder()
                .url("$host/embedhelper.php")
                .post(formBody)
                .header("User-Agent", headers["User-Agent"] ?: "")
                .header("Referer", finalUrl)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()

            val helperBody = client.newCall(helperRequest).execute().use { it.body.string() }
            val jsonObject = json.parseToJsonElement(helperBody).jsonObject
            val siteUrls = jsonObject["siteUrls"]?.jsonObject ?: emptyMap()
            val siteFriendlyNames = jsonObject["siteFriendlyNames"]?.jsonObject ?: emptyMap()
            val mresultElement = jsonObject["mresult"]

            val mresultString = when {
                mresultElement == null -> null

                mresultElement is JsonPrimitive && mresultElement.isString -> {
                    val base64Str = mresultElement.content
                    try {
                        String(Base64.decode(base64Str, Base64.DEFAULT), Charsets.UTF_8)
                    } catch (_: Exception) {
                        base64Str
                    }
                }

                else -> mresultElement.toString()
            }

            val mresultObject = if (!mresultString.isNullOrBlank()) {
                json.parseToJsonElement(mresultString).jsonObject
            } else {
                null
            } ?: return@parallelCatchingFlatMap emptyList()

            mresultObject.mapNotNull { (key, pathElement) ->
                val path = pathElement.jsonPrimitive.content.trimStart('/')
                val base = siteUrls[key]?.jsonPrimitive?.content?.trimEnd('/') ?: return@mapNotNull null
                val fullUrl = "$base/$path"
                val friendlyName = siteFriendlyNames[key]?.jsonPrimitive?.content ?: key

                val type = when {
                    friendlyName.equals("FileMoon", ignoreCase = true) ||
                        friendlyName.equals("Fmoon", ignoreCase = true) ||
                        friendlyName.equals("byse", ignoreCase = true) ||
                        base.contains("bysetayico", ignoreCase = true) ||
                        base.contains("filemoon", ignoreCase = true) -> "filemoon"

                    friendlyName.contains("Streamwish", ignoreCase = true) ||
                        friendlyName.contains("Cdnwish", ignoreCase = true) ||
                        friendlyName.contains("Wish", ignoreCase = true) ||
                        base.contains("streamwish", ignoreCase = true) ||
                        base.contains("wishembed", ignoreCase = true) -> "streamwish"

                    friendlyName.contains("Vidhide", ignoreCase = true) ||
                        friendlyName.contains("Animezia", ignoreCase = true) ||
                        friendlyName.contains("StreamHG", ignoreCase = true) ||
                        friendlyName.contains("EarnVids", ignoreCase = true) ||
                        base.contains("hanerix", ignoreCase = true) ||
                        base.contains("smoothpre", ignoreCase = true) ||
                        base.contains("vidhide", ignoreCase = true) ||
                        base.contains("vidshow", ignoreCase = true) -> "vidhide"

                    friendlyName.equals("Buzzheavier", ignoreCase = true) ||
                        base.contains("buzzheavier", ignoreCase = true) -> "buzzheavier"

                    friendlyName.contains("StreamP2p", ignoreCase = true) ||
                        friendlyName.contains("RpmShare", ignoreCase = true) ||
                        friendlyName.contains("UpnShare", ignoreCase = true) ||
                        base.contains("p2pplay", ignoreCase = true) ||
                        base.contains("strp2p", ignoreCase = true) -> "streamp2p"

                    else -> return@mapNotNull null
                }

                Hoster(hosterName = friendlyName, hosterUrl = "$type|$fullUrl|$friendlyName")
            }
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val parts = hoster.hosterUrl.split("|", limit = 3)
        val type = parts.getOrNull(0) ?: return@withContext emptyList()
        val fullUrl = parts.getOrNull(1) ?: return@withContext emptyList()
        val friendlyName = parts.getOrNull(2) ?: hoster.hosterName

        val videos = runCatching {
            when (type) {
                "filemoon" -> FilemoonExtractor(client).videosFromUrl(fullUrl, "FileMoon - ")
                "dood" -> DoodExtractor(client).videosFromUrl(fullUrl, "DoodStream")
                "streamwish" -> StreamWishExtractor(client, headers).videosFromUrl(fullUrl, "StreamWish")
                "vidhide" -> VidHideExtractor(client, headers).videosFromUrl(fullUrl) { "VidHide - $it" }
                "buzzheavier" -> BuzzheavierExtractor(client, headers).videosFromUrl(fullUrl, "Buzzheavier - ")
                "streamp2p" -> StreamP2PExtractor(client, headers).videosFromUrl(fullUrl, friendlyName)
                else -> emptyList()
            }
        }.getOrDefault(emptyList())

        m3u8Integration.processVideoList(videos.sortVideos())
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(quality) },
                { it.videoTitle.contains("In-House") },
                { it.videoTitle.contains("Cloudflare") },
                { it.videoTitle.contains("Tiktok") },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also { screen.addPreference(it) }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        GenreFilter(),
        LanguageFilter(),
        QualityFilter(),
        OttFilter(),
    )

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category/Type",
            arrayOf(
                "All",
                "Animated",
                "Animated Series",
                "Animated Movies",
                "Anime Series",
                "Anime Movies",
                "Cartoon Network",
                "Disney XD India",
                "Disney",
                "Disney Channel India",
                "Hungama",
                "Just Kids Sahara TV",
                "Marvel HQ",
                "Zee Cafe",
                "Sony Yay",
                "Nick India",
                "Sonic Nickelodeon",
                "ETV Bal Bharat",
                "Big Magic",
                "Kids Zone Plus",
            ),
        )

    private val categoryPaths = arrayOf(
        "",
        "category/animated",
        "category/animated/animated-series",
        "category/animated/animation-movies",
        "category/anime/anime-series",
        "category/anime/anime-movies",
        "category/channel-list/cartoon-network",
        "category/channel-list/disney-xd-india",
        "category/channel-list/disney",
        "category/channel-list/disny-channel-india",
        "category/channel-list/hungama",
        "category/channel-list/just-kids-sahara-tv",
        "category/channel-list/marvel-hq",
        "category/channel-list/zee-cafe",
        "category/channel-list/sony-yay",
        "category/channel-list/nick-india",
        "category/channel-list/sonic-nickelodean",
        "category/channel-list/etv-bal-bharat",
        "category/gener/big-magic",
        "category/channel-list/kinds-zone-pluse",
    )

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            arrayOf(
                "All",
                "Action",
                "Adventure",
                "Family",
                "Ecchi",
                "Shounen",
                "Supernatural",
                "Romance",
                "Sci-Fi",
                "Thriller",
                "Fantasy",
                "Comedy",
                "Drama",
                "Horror",
                "Magical Animated",
                "Martial Arts",
                "Mystery",
                "Harem",
                "18+",
                "Hentai",
            ),
        )

    private val genrePaths = arrayOf(
        "",
        "category/gener/action",
        "category/gener/advanture",
        "category/gener/family",
        "category/gener/ecchi",
        "category/gener/shounen",
        "category/gener/supernatural",
        "category/gener/romance",
        "category/gener/sci-fic",
        "category/gener/thriller",
        "category/gener/fantasy",
        "category/gener/comedy",
        "category/gener/drama-gener",
        "category/gener/horror",
        "category/gener/magical-animated",
        "category/gener/martial-arts",
        "category/gener/mystery",
        "category/gener/harem",
        "category/gener/18",
        "category/gener/hentai",
    )

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Language",
            arrayOf(
                "All",
                "Hindi",
                "Tamil",
                "Telugu",
                "Malayalam",
                "Kannada",
                "Urdu Dub",
                "Hindi Sub",
                "Fan Dub",
                "English",
                "Dual Audio",
                "Multi Audio",
            ),
        )

    private val languagePaths = arrayOf(
        "",
        "category/language/hindi",
        "category/language/tamil",
        "category/language/telugu",
        "category/language/malayalam",
        "category/language/kannada",
        "category/language/urdu-dub",
        "category/language/hindi-sub",
        "category/language/fan-dub",
        "category/language/english",
        "category/language/dual-audio",
        "category/language/multi-audio",
    )

    private class QualityFilter :
        AnimeFilter.Select<String>(
            "Quality",
            arrayOf(
                "All",
                "1080p",
                "720p",
                "480p",
                "576p",
                "360p",
            ),
        )

    private val qualityPaths = arrayOf(
        "",
        "category/quality/1080p",
        "category/quality/720p",
        "category/quality/480p",
        "category/quality/576p",
        "category/quality/360p",
    )

    private class OttFilter :
        AnimeFilter.Select<String>(
            "OTT Network",
            arrayOf(
                "All",
                "Crunchyroll",
                "AnimeTimes",
                "Ani-One India",
                "Amazon Prime Video",
                "Netflix",
                "Jio Cinema",
                "Zee5",
                "Apple TV",
                "Hotstar",
            ),
        )

    private val ottPaths = arrayOf(
        "",
        "category/ott-network/crunchyroll",
        "category/ott-network/animetimes",
        "category/ott-network/ani-one-india",
        "category/ott-network/amazon-prime-video",
        "category/ott-network/netflix",
        "category/ott-network/jio-cinema",
        "category/ott-network/zee5",
        "category/ott-network/apple-tv",
        "category/ott-network/hotstar-2",
    )

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_VALUES = arrayOf("1080", "720", "480", "360")
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")

        private val EPISODE_NUMBER_REGEX = Regex("Episode\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val HAS_EPISODE_REGEX = Regex("Episode\\s*\\d+", RegexOption.IGNORE_CASE)
    }

    class StreamP2PExtractor(private val client: OkHttpClient, private val headers: Headers) {
        fun videosFromUrl(url: String, prefix: String = "StreamP2P"): List<Video> {
            val strmp2Id = url.substringAfterLast("embed/").substringAfterLast("/").substringBefore("?").substringBefore("#")
            val apiHost = "https://cloudy.p2pplay.pro"
            val apiUrl = "$apiHost/api/v1/video?id=$strmp2Id&w=1920&h=1080&r=pro.iqsmartgames.com"

            val reqHeaders = headers.newBuilder()
                .set("Referer", "https://clswine.strp2p.com/")
                .set("Origin", "https://clswine.strp2p.com")
                .build()

            val response = client.newCall(GET(apiUrl, reqHeaders)).execute()
            if (response.code != 200) {
                response.close()
                return emptyList()
            }
            val encryptedHex = response.body.string().trim()
            response.close()

            val decryptedJson = tryDecrypt(encryptedHex) ?: return emptyList()
            val jsonObject = Json.parseToJsonElement(decryptedJson).jsonObject
            val streamingConfigStr = jsonObject["streamingConfig"]?.jsonPrimitive?.content ?: return emptyList()
            val streamingConfig = Json.parseToJsonElement(streamingConfigStr).jsonObject
            val order = streamingConfig["order"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            val adjust = streamingConfig["adjust"]?.jsonObject ?: emptyMap()

            val videoList = mutableListOf<Video>()

            fun addVideo(streamPath: String, hostName: String, params: Map<String, String>) {
                val base = if (streamPath.startsWith("//")) {
                    "https:$streamPath"
                } else if (streamPath.startsWith("http")) {
                    streamPath
                } else {
                    "$apiHost/${streamPath.trimStart('/')}"
                }

                val builder = base.toHttpUrlOrNull()?.newBuilder() ?: return
                params.forEach { (k, v) ->
                    builder.setQueryParameter(k, v)
                }
                val finalUrl = builder.build().toString()

                val subtitleTracks = mutableListOf<Track>()
                jsonObject["subtitle"]?.jsonObject?.forEach { (lang, subPathElement) ->
                    val subPath = subPathElement.jsonPrimitive.content.substringBefore("#")
                    val subUrl = if (subPath.startsWith("http")) subPath else "$apiHost/${subPath.trimStart('/')}"
                    subtitleTracks.add(Track(subUrl, lang))
                }

                videoList.add(
                    Video(
                        videoUrl = finalUrl,
                        videoTitle = "$prefix - $hostName",
                        headers = reqHeaders,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }

            order.forEach { host ->
                val hostConfig = adjust[host]?.jsonObject
                val disabled = hostConfig?.get("disabled")?.jsonPrimitive?.booleanOrNull ?: false
                if (disabled) return@forEach

                val rawParams = hostConfig?.get("params")
                val params = mutableMapOf<String, String>()
                if (rawParams != null && rawParams is JsonObject) {
                    rawParams.forEach { (k, v) ->
                        params[k] = v.jsonPrimitive.content
                    }
                }

                when (host) {
                    "Cloudflare" -> {
                        val cfPath = jsonObject["cf"]?.jsonPrimitive?.contentOrNull
                        if (!cfPath.isNullOrBlank()) {
                            addVideo(cfPath, "Cloudflare", params)
                        }
                    }

                    "Tiktok" -> {
                        val tiktokPath = jsonObject["hlsVideoTiktok"]?.jsonPrimitive?.contentOrNull
                        if (!tiktokPath.isNullOrBlank()) {
                            addVideo(tiktokPath, "Tiktok", params)
                        }
                    }

                    "Google" -> {
                        val googlePath = jsonObject["hlsVideoGoogle"]?.jsonPrimitive?.contentOrNull
                        if (!googlePath.isNullOrBlank()) {
                            addVideo(googlePath, "Google", params)
                        }
                    }

                    "In-House" -> {
                        val sourcePath = jsonObject["source"]?.jsonPrimitive?.contentOrNull
                        if (!sourcePath.isNullOrBlank()) {
                            addVideo(sourcePath, "In-House", params)
                        }
                    }
                }
            }

            return videoList
        }

        private fun tryDecrypt(encryptedHex: String): String? {
            val key = "kiemtienmua911ca".toByteArray(Charsets.UTF_8)
            val ivs = listOf("1234567890oiuytr", "0123456789abcdef")

            for (ivStr in ivs) {
                try {
                    val iv = ivStr.toByteArray(Charsets.UTF_8)
                    val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                    val keySpec = javax.crypto.spec.SecretKeySpec(key, "AES")
                    val ivSpec = javax.crypto.spec.IvParameterSpec(iv)
                    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, ivSpec)

                    val encryptedBytes = encryptedHex.chunked(2)
                        .map { it.toInt(16).toByte() }
                        .toByteArray()

                    val decryptedBytes = cipher.doFinal(encryptedBytes)
                    val decrypted = String(decryptedBytes, Charsets.UTF_8)
                    if (decrypted.contains("streamingConfig")) {
                        return decrypted
                    }
                } catch (e: Exception) {
                    // ignore
                }
            }
            return null
        }
    }
}
