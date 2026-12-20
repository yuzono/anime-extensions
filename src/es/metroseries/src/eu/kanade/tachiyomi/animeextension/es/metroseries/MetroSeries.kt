package eu.kanade.tachiyomi.animeextension.es.metroseries

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element

@Source
abstract class MetroSeries :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("[LAT]", "[SUB]", "[CAST]")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "YourUpload"
        private val SERVER_LIST = arrayOf(
            "YourUpload",
            "BurstCloud",
            "Voe",
            "StreamWish",
            "Mp4Upload",
            "Fastream",
            "Upstream",
            "Filemoon",
        )
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/cartelera-series/page/$page", headers)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val elements = document.select(".post")
        val nextPage = document.select(".nav-links .current ~ a").any()
        val animeList = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst(".lnk-blk")?.attr("abs:href") ?: "")
                title = element.selectFirst(".entry-header .entry-title")?.text() ?: ""
                description = element.select(".entry-content p").text()
                thumbnail_url = element.selectFirst(".post-thumbnail figure img")?.let { getImageUrl(it) }
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(GET("$baseUrl/?s=$query", headers)).awaitSuccess().use(::popularParse)

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedAnime = detailsParse(response).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsParse(response: Response): SAnime {
        val document = response.useAsJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("aside .entry-header .entry-title")?.text() ?: ""
            description = document.select("aside .description p:not([class])").joinToString { it.text() }
            thumbnail_url = document.selectFirst(".post-thumbnail img")?.let { getImageUrl(it)?.replace("/w185/", "/w500/") }
            genre = document.select(".genres a").joinToString { it.text() }
            status = if (document.location().contains("pelicula")) SAnime.COMPLETED else SAnime.UNKNOWN
        }
    }

    private fun getImageUrl(element: Element): String? = when {
        element.hasAttr("data-src") -> element.attr("abs:data-src")
        element.hasAttr("src") -> element.attr("abs:src")
        else -> null
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val referer = response.request.url.toString()
        return if (referer.contains("pelicula")) {
            listOf(
                SEpisode.create().apply {
                    episode_number = 1f
                    name = "Película"
                    setUrlWithoutDomain(referer)
                },
            )
        } else {
            val chunkSize = Runtime.getRuntime().availableProcessors()
            document.select(".sel-temp a")
                .sortedByDescending { it.attr("data-season") }
                .chunked(chunkSize).flatMap { chunk ->
                    chunk.parallelCatchingFlatMapBlocking { season ->
                        getDetailSeason(season, referer)
                    }
                }.sortedByDescending {
                    it.name.substringBeforeLast("-")
                }
        }
    }

    private suspend fun getDetailSeason(element: Element, referer: String): List<SEpisode> {
        val post = element.attr("data-post")
        val season = element.attr("data-season")
        val formBody = FormBody.Builder()
            .add("action", "action_select_season")
            .add("season", season)
            .add("post", post)
            .build()

        val request = Request.Builder()
            .url("$baseUrl/wp-admin/admin-ajax.php")
            .post(formBody)
            .header("Origin", baseUrl)
            .header("Referer", referer)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .build()
        val detail = client.newCall(request).awaitSuccess().useAsJsoup()

        return detail.select(".post").reversed().mapIndexed { idx, it ->
            val epNumber = try {
                it.select(".entry-header .num-epi").text().substringAfter("x").substringBefore("–").trim()
            } catch (_: Exception) {
                "${idx + 1}"
            }

            SEpisode.create().apply {
                setUrlWithoutDomain(it.select("a").attr("abs:href"))
                name = "T$season - Episodio $epNumber"
                episode_number = epNumber.toFloat()
            }
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        return document.select(".aa-tbs-video a").parallelCatchingFlatMapBlocking {
            val lang = it.select(".server").text().lowercase()
            val prefix = when {
                lang.contains("latino") -> "[LAT]"
                lang.contains("castellano") -> "[CAST]"
                lang.contains("sub") || lang.contains("vose") -> "[SUB]"
                else -> ""
            }

            val ide = it.attr("href")
            var src = document.select("$ide iframe").attr("data-src").replace("#038;", "&").replace("&amp;", "")
            if (src.contains("metro")) {
                src = client.newCall(GET(src)).awaitSuccess().useAsJsoup().selectFirst("iframe")?.attr("src") ?: ""
            }

            when {
                src.contains("fastream") -> {
                    if (src.contains("emb.html")) {
                        val key = src.split("/").last()
                        src = "https://fastream.to/embed-$key.html"
                    }
                    FastreamExtractor(client, headers).videosFromUrl(src, needsSleep = false, prefix = "$prefix Fastream:")
                }

                src.contains("upstream") -> {
                    UpstreamExtractor(client).videosFromUrl(src, prefix = "$prefix ")
                }

                src.contains("yourupload") -> {
                    YourUploadExtractor(client).videoFromUrl(src, headers, prefix = "$prefix ")
                }

                src.contains("voe") -> {
                    VoeExtractor(client, headers).videosFromUrl(src, prefix = "$prefix ")
                }

                src.contains("wishembed") || src.contains("streamwish") || src.contains("wish") -> {
                    StreamWishExtractor(client, headers).videosFromUrl(src) { "$prefix StreamWish:$it" }
                }

                src.contains("mp4upload") -> {
                    Mp4uploadExtractor(client).videosFromUrl(src, headers, prefix = "$prefix ")
                }

                src.contains("burst") -> {
                    BurstCloudExtractor(client).videoFromUrl(src, headers = headers, prefix = "$prefix ")
                }

                src.contains("filemoon") || src.contains("moonplayer") -> {
                    FilemoonExtractor(client).videosFromUrl(src, headers = headers, prefix = "$prefix Filemoon:")
                }

                else -> emptyList()
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }
}
