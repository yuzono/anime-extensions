package eu.kanade.tachiyomi.animeextension.all.jable

import android.content.SharedPreferences
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy

@Source
abstract class Jable : AniSource() {
    override val supportsLatest: Boolean
        get() = true

    private val preferences by getPreferencesLazy()
    private val json by injectLazy<Json>()
    private var tagsUpdated = false

    // =============================== Popular ==============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = searchRequest("hot", page, popularFilter)

    private fun popularParse(response: Response): AnimesPage = latestParse(response)

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = searchRequest("latest-updates", page, latestFilter)

    private fun latestParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        if (!tagsUpdated) {
            tagsUpdated = preferences.saveTags(
                doc.select("a.tag").associate {
                    it.ownText() to it.attr("href").substringAfter(baseUrl).removePrefix("/")
                        .removeSuffix("/")
                },
            )
        }
        return AnimesPage(
            doc.select(".container .video-img-box").map {
                SAnime.create().apply {
                    setUrlWithoutDomain(it.select(".img-box a").attr("href"))
                    thumbnail_url = it.select(".img-box img").attr("data-src")
                    title = it.select(".detail .title").text()
                }
            },
            true,
        )
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchParse(response: Response) = latestParse(response)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request = if (query.isNotEmpty()) {
        searchRequest(
            "search/$query",
            page,
            AnimeFilterList(filters.list + defaultSearchFunctionFilter),
            query = query,
        )
    } else {
        val path = filters.list.filterIsInstance<TagFilter>()
            .firstOrNull()?.selected?.second?.takeUnless { it.isEmpty() } ?: "hot"
        searchRequest(path, page, AnimeFilterList(filters.list + commonVideoListFuncFilter))
    }

    private fun searchRequest(
        path: String,
        page: Int,
        filters: AnimeFilterList = AnimeFilterList(),
        query: String = "",
    ): Request {
        val urlBuilder = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("$path/")
            .addQueryParameter("lang", lang.toRequestLang())
        if (tagsUpdated) {
            // load whole page for update filter tags info
            urlBuilder.addQueryParameter("mode", "async")
        }
        filters.list.forEach {
            when (it) {
                is BlockFunctionFilter -> {
                    urlBuilder.addQueryParameter("function", it.selected.functionName)
                        .addQueryParameter("block_id", it.selected.blockId)
                }

                is SortFilter -> {
                    if (it.selected.second.isNotEmpty()) {
                        urlBuilder.addQueryParameter("sort_by", it.selected.second)
                    }
                }

                else -> {}
            }
        }
        if (query.isNotEmpty()) {
            urlBuilder.addQueryParameter("q", query)
        }
        urlBuilder.addQueryParameter("from", "%02d".format(page))
            .addQueryParameter("_", System.currentTimeMillis().toString())
        return GET(urlBuilder.build())
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) {
            val document = client.newCall(detailsRequest(anime)).awaitSuccess().use { it.asJsoup() }
            detailsParse(document).apply { url = anime.url }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    name = "Episode"
                    url = anime.url
                },
            )
        } else {
            episodes
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}?lang=${lang.toRequestLang()}", headers)

    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        val info = document.select(".info-header")
        title = info.select(".header-left h4").text()
        author = info.select(".header-left .model")
            .joinToString { it.select("span[title]").attr("title") }
        genre = document.select(".tags a").joinToString { it.text() }
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        status = SAnime.COMPLETED
        description = info.select(".header-right").text()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val doc = response.asJsoup()
        val videoUrl = doc.selectFirst("script:containsData(var hlsUrl)")!!.data()
            .substringAfter("var hlsUrl = '").substringBefore("'")
        return listOf(Video(videoUrl = videoUrl, videoTitle = "Default"))
    }

    // =============================== Filters ==============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(
            intl.filterPopularSortTitle,
            arrayOf(
                "" to "",
                intl.hotMonth to "video_viewed_month",
                intl.hotWeek to "video_viewed_week",
                intl.hotDay to "video_viewed_today",
                intl.hotAll to "video_viewed",
            ),
        ),
        TagFilter(
            intl.filterTagTitle,
            buildList {
                add("" to "")
                preferences.getTags()?.forEach {
                    add(it.key to it.value)
                }
            }.toTypedArray(),
        ),
        SortFilter(
            intl.filterTagsSortTitle,
            arrayOf(
                "" to "",
                intl.sortLatestUpdate to "post_date",
                intl.sortMostView to "video_viewed",
                intl.sortMostFavorite to "most_favourited",
                intl.sortRecentBest to "post_date_and_popularity",
            ),
        ),
    )

    private fun SharedPreferences.getTags(): Map<String, String>? {
        val savedStr = getString("${lang}_$PREF_KEY_TAGS", null)
        if (savedStr.isNullOrEmpty()) {
            return null
        }
        return json.decodeFromString<Map<String, String>>(savedStr)
    }

    private fun SharedPreferences.saveTags(tags: Map<String, String>): Boolean {
        if (tags.isNotEmpty()) {
            edit().putString("${lang}_$PREF_KEY_TAGS", json.encodeToString(tags)).apply()
            return true
        }
        return false
    }

    private fun String.toRequestLang(): String {
        if (this == "ja") return "jp"
        return this
    }

    private val intl by lazy {
        JableIntl(lang)
    }

    private val commonVideoListFuncFilter by lazy {
        BlockFunctionFilter(
            intl.popular,
            arrayOf(BlockFunction(intl.popular, "list_videos_common_videos_list")),
        )
    }

    private val defaultSearchFunctionFilter by lazy {
        BlockFunctionFilter("", arrayOf(BlockFunction("", "list_videos_videos_list_search_result")))
    }

    private val popularFilter by lazy {
        AnimeFilterList(
            commonVideoListFuncFilter,
            SortFilter(
                intl.hotWeek,
                arrayOf(intl.hotWeek to "video_viewed_week"),
            ),
        )
    }

    private val latestFilter by lazy {
        AnimeFilterList(
            BlockFunctionFilter(
                intl.latestUpdate,
                arrayOf(BlockFunction(intl.latestUpdate, "list_videos_latest_videos_list")),
            ),
            SortFilter(
                intl.sortLatestUpdate,
                arrayOf(intl.sortLatestUpdate to "post_date"),
            ),
        )
    }

    companion object {
        const val PREF_KEY_TAGS = "pref_key_tags"
    }
}
