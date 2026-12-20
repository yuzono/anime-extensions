package eu.kanade.tachiyomi.animeextension.all.javgg

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Javgg :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "VidHide"
        private const val LEGACY_SERVER_STREAMHIDEVID = "StreamHideVid"

        private val SERVER_LIST = arrayOf(
            "VidHide",
            "Vidara",
            "StreamWish",
            "StreamHG",
            "Voe",
            "Okru",
            "YourUpload",
            "FileLions",
            "TurboPlay",
        )
    }

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        status = SAnime.COMPLETED
        description = document.selectFirst("#cover h1")?.text()
        document.select("#cover .jav-meta-row").forEach { row ->
            val tags = row.select(".taglist a").joinToString { it.text() }.ifEmpty { return@forEach }
            when (row.selectFirst(".owye2")?.text()) {
                "Genres:" -> genre = tags
                "Cast:" -> artist = tags
                "Maker:" -> author = tags
            }
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/trending/page/$page", headers)).await().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val elements = document.select("article[id*=post-]")
        val nextPage = document.select("#nextpagination").any()
        val animeList = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")!!.attr("abs:href"))
                title = element.selectFirst(".data h3")!!.text()
                thumbnail_url = element.selectFirst(".poster img")?.imageUrl()
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(GET("$baseUrl/new-post/page/$page", headers)).await().use(::popularParse)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val url = "$baseUrl/jav/page/$page".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .build()
        return client.newCall(GET(url, headers)).await().use(::searchParse)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val elements = document.select(".result-item article")
        val nextPage = document.select("#nextpagination").any()
        val animeList = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")!!.attr("abs:href"))
                title = element.selectFirst(".details .title")!!.text()
                thumbnail_url = element.selectFirst(".image img")?.imageUrl()
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    override fun String.stripKeywordForRelatedAnimes(): List<String> {
        val regexWhitespace = Regex("\\s+")
        val regexSpecialCharacters =
            Regex("([-!~#$%^&*+_|/\\\\,?:;'“”‘’\"<>(){}\\[\\]。・～：—！？、―«»《》〘〙【】「」｜]|\\s-|-\\s|\\s\\.|\\.\\s)")
        val regexNumberOnly = Regex("^\\d+$")

        return replace(regexSpecialCharacters, " ")
            .split(regexWhitespace)
            .map {
                // remove number only
                it.replace(regexNumberOnly, "")
                    .lowercase()
            }
            // exclude single character
            .filter { it.length > 1 }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url, headers).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    private fun episodesParse(document: Document): List<SEpisode> {
        if (document.selectFirst(".dooplay_player_option") == null) return emptyList()
        return listOf(
            SEpisode.create().apply {
                name = "Episode 1"
                episode_number = 1F
                setUrlWithoutDomain(document.location())
            },
        )
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, headers).useAsJsoup()
        return document.select(".dooplay_player_option").mapNotNull { option ->
            val numOpt = option.attr("data-nume").ifEmpty { return@mapNotNull null }
            val iframe = document.selectFirst("#source-player-$numOpt iframe") ?: return@mapNotNull null
            val embedUrl = iframe.absUrl("src").ifEmpty { iframe.absUrl("data-src") }
                .ifEmpty { return@mapNotNull null }
            val rawServer = option.selectFirst(".server")?.attr("data-text").orEmpty()
            val server = serverName(embedUrl, rawServer) ?: return@mapNotNull null
            val part = option.selectFirst(".title")?.text().orEmpty()
            Hoster(
                hosterUrl = embedUrl,
                hosterName = if (part.isNotEmpty() && !part.equals("Server", true)) "$server - $part" else server,
                internalData = server,
            )
        }.sortHosters()
    }

    // The embed host decides; the option's label only names hosts it doesn't know (vidjavgg.xyz, abjav.xyz).
    // Null for servers fetchVideoList has no extractor for (dood, f4scom, ...).
    private fun serverName(url: String, rawServer: String): String? {
        val host = url.toHttpUrlOrNull()?.host ?: return null
        return hostServer(host) ?: labelServer(rawServer.lowercase())
    }

    private fun hostServer(host: String): String? = when {
        "vidara" in host || "gasobni" in host -> "Vidara"
        "streamhg" in host -> "StreamHG"
        listOf("earnvid", "vidhide", "streamhide", "guccihide", "streamvid").any { it in host } -> "VidHide"
        listOf("streamwish", "wishembed", "strwish", "wishfast", "dwish").any { it in host } -> "StreamWish"
        "filelions" in host || "fviplions" in host -> "FileLions"
        "voe" in host -> "Voe"
        host == "ok.ru" || host.endsWith(".ok.ru") -> "Okru"
        "yourupload" in host -> "YourUpload"
        "turboplay" in host -> "TurboPlay"
        else -> null
    }

    private fun labelServer(server: String): String? = when {
        "vidara" in server -> "Vidara"
        "streamhg" in server -> "StreamHG"
        "vidhide" in server -> "VidHide"
        "wish" in server -> "StreamWish"
        "lion" in server -> "FileLions"
        "voe" in server -> "Voe"
        "okru" in server -> "Okru"
        "yourupload" in server -> "YourUpload"
        "turboplay" in server -> "TurboPlay"
        else -> null
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val name = hoster.hosterName
        return when (hoster.internalData) {
            "Vidara" -> extractVidara(url, name)

            "VidHide", "StreamHG" -> {
                val extHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
                VidHideExtractor(client, extHeaders).videosFromUrl(url) { "$name - $it" }
            }

            "StreamWish" -> {
                val origin = url.toHttpUrl().let { "${it.scheme}://${it.host}" }
                val docHeaders = headers.newBuilder()
                    .set("Origin", origin)
                    .set("Referer", "$origin/")
                    .build()
                StreamWishExtractor(client, docHeaders).videosFromUrl(url) { "$name - $it" }
            }

            "FileLions" -> StreamWishExtractor(client, headers).videosFromUrl(url) { "$name - $it" }

            "Voe" -> VoeExtractor(client, headers).videosFromUrl(url)

            "Okru" -> OkruExtractor(client).videosFromUrl(url)

            "YourUpload" -> YourUploadExtractor(client).videoFromUrl(url, headers = headers)

            "TurboPlay" -> extractTurboPlay(url, name)

            else -> emptyList()
        }.sortVideos()
    }

    private suspend fun extractVidara(url: String, name: String): List<Video> {
        val embedUrl = url.toHttpUrl()
        val segments = embedUrl.pathSegments.filter(String::isNotEmpty)
        val prefixIndex = segments.indexOfFirst { it == "e" || it == "v" }
        val filecode = (if (prefixIndex >= 0) segments.getOrNull(prefixIndex + 1) else segments.lastOrNull())
            ?: return emptyList()
        val body = VidaraRequest(filecode, "web").toJsonRequestBody()

        // The embed host serves the API; the others are fallbacks for when it is down.
        val hosts = listOf(embedUrl.host, "vidara.so", "gasobni.com").distinct()
        for (host in hosts) {
            val apiHeaders = headers.newBuilder()
                .set("Referer", url)
                .set("Origin", "https://$host")
                .build()

            val videos = try {
                val data = client.post("https://$host/api/stream", apiHeaders, body)
                    .parseAs<VidaraResponse>()
                val streamUrl = data.streamingUrl?.takeIf(String::isNotBlank) ?: continue
                playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "https://$host/",
                    videoNameGen = { "$name - $it" },
                    subtitleList = data.subtitleTracks(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (videos.isNotEmpty()) return videos
        }
        return emptyList()
    }

    private suspend fun extractTurboPlay(url: String, name: String): List<Video> {
        val turboDocument = client.get(url, headers).useAsJsoup()
        val masterUrl = turboDocument.selectFirst("#video_player")?.absUrl("data-hash")
            ?.ifEmpty { null }
            ?: return emptyList()
        val origin = turboDocument.location().toHttpUrl().let { "${it.scheme}://${it.host}" }
        val customHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", origin)
            .set("Referer", "$origin/")
            .build()
        return listOf(Video(videoUrl = masterUrl, videoTitle = name, headers = customHeaders))
    }

    private val preferredServer: String
        get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
            .let { if (it == LEGACY_SERVER_STREAMHIDEVID) "VidHide" else it }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferredServer
        return sortedByDescending { it.hosterName.startsWith(server, true) }
    }

    private fun Element.imageUrl(): String? = sequenceOf("data-src", "data-lazy-src", "src")
        .map(::absUrl)
        .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferredServer
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        if (preferences.getString(PREF_SERVER_KEY, null) == LEGACY_SERVER_STREAMHIDEVID) {
            preferences.edit().putString(PREF_SERVER_KEY, "VidHide").apply()
        }

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }

    @Serializable
    private class VidaraRequest(
        private val filecode: String,
        private val device: String,
    )

    @Serializable
    private class VidaraResponse(
        @SerialName("streaming_url") val streamingUrl: String? = null,
        private val subtitles: List<VidaraSubtitle>? = null,
    ) {
        fun subtitleTracks() = subtitles.orEmpty().mapNotNull { sub ->
            sub.filePath?.takeIf(String::isNotBlank)?.let { Track(it, sub.language ?: "Subtitle") }
        }
    }

    @Serializable
    private class VidaraSubtitle(
        @SerialName("file_path") val filePath: String? = null,
        val language: String? = null,
    )
}
