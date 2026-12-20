package eu.kanade.tachiyomi.animeextension.zh.xiaoxintv

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy

private object HotSortFilter :
    PathFilter(FilterType.SORT.title, arrayOf(SearchSort("人气", "hits")))

@Source
abstract class Xiaoxintv : AniSource() {
    override val supportsLatest: Boolean
        get() = true

    private val majorSearchTypeSet: Array<SearchType>
        get() = defaultMajorSearchTypeSet
    private val searchSortTypeSet: Array<SearchSort>
        get() = defaultSortTypeSet
    private val filterUpdateRecord by lazy {
        majorSearchTypeSet.associateWith {
            false
        }.toMutableMap()
    }
    private val json by injectLazy<Json>()
    private val preferences by getPreferencesLazy()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val updatedAnime = if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                detailsParse(response).apply { url = anime.url }
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        }
        return SAnimeUpdate(anime = updatedAnime, episodes = updatedEpisodes)
    }

    private fun detailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            thumbnail_url =
                document.select(".myui-vodlist__thumb.picture img").attr("data-original")
            url = document.select(".myui-vodlist__thumb.picture").attr("href")
            title = document.select(".myui-content__detail .title").text()
            author = document.selectFirst("p.data:contains(主演：)")?.text()
            artist = document.selectFirst("p.data:contains(导演：)")?.text()
            description = document.selectFirst("p.data:contains(简介：)")?.ownText()
        }
    }

    // ============================== Episodes ==============================
    private fun episodesParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return document.select("#playlist1 ul li").mapIndexed { index, element ->
            SEpisode.create().apply {
                url = element.select("a").attr("href")
                name = element.attr("title")
                episode_number = index.toFloat()
            }
        }.reversed()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val videoUrl = findVideoUrl(document)
        return listOf(Video(videoUrl = videoUrl, videoTitle = "小宝影院"))
    }

    private fun findVideoUrl(document: Document): String {
        val script = document.select("script:containsData(player_aaaa)").first()!!.data()
        val info = script.substringAfter("player_aaaa=").let { json.parseToJsonElement(it) }
        return info.jsonObject["url"]!!.jsonPrimitive.content
    }

    // =============================== Latest ===============================
    private fun latestParse(response: Response): AnimesPage = searchFilterParse(response)

    private fun latestRequest(page: Int) = searchRequest(
        page,
        "",
        AnimeFilterList(
            majorSearchTypeSet[0].toFilter(),
        ),
    )

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    // ============================== Popular ===============================
    private fun popularParse(response: Response): AnimesPage = searchFilterParse(response)

    private fun popularRequest(page: Int) = searchRequest(
        page,
        "",
        AnimeFilterList(
            majorSearchTypeSet[0].toFilter(),
            HotSortFilter,
        ),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    // =============================== Search ===============================
    private fun searchParse(response: Response): AnimesPage {
        val requestUrl = response.request.url.toString()
        if (requestUrl.contains("/vod/search")) {
            return searchKeywordParse(response)
        }
        return searchFilterParse(response)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchFilterParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        tryUpdateFilters(response.request, document)
        val items = document.select(".myui-vodlist__box").map {
            SAnime.create().apply {
                val thumbNode = it.select(".myui-vodlist__thumb")
                url = thumbNode.attr("href")
                thumbnail_url = thumbNode.attr("data-original")
                title = thumbNode.attr("title")
            }
        }
        val nextPageUrl = document.select(".myui-page a:contains(下一页)").attr("href")
        return AnimesPage(items, !response.request.url.toString().endsWith(nextPageUrl))
    }

    private fun tryUpdateFilters(request: Request, document: Document) {
        val requestUrl = request.url.toString()
        val match = filterUpdateRecord.firstNotNullOfOrNull {
            if (requestUrl.endsWith(it.key.toPath())) {
                it.key
            } else {
                null
            }
        }
        if (match == null || filterUpdateRecord[match] == true) {
            return
        }
        filterUpdateRecord[match] = true
        var typeList: List<SearchType> = emptyList()
        var langList: List<SearchLang> = emptyList()
        var yearList: List<SearchYear> = emptyList()
        var regionList: List<SearchRegion> = emptyList()
        var classList: List<SearchClass> = emptyList()
        document.select(".myui-panel_bd .myui-screen__list").forEach {
            val li = it.select("li a")
            val key = li[0].text()
            val options = li.drop(1)
            when (key) {
                FilterType.TYPE.title -> {
                    typeList = options.mapIndexed { index, element ->
                        SearchType(
                            element.text(),
                            element.attr("href").substringAfter("id/")
                                .substringBefore("/").removeSuffix(".html"),
                            ignore = index == 0,
                        )
                    }
                }

                FilterType.LANG.title -> {
                    langList = options.mapIndexed { index, element ->
                        SearchLang(element.text(), ignore = index == 0)
                    }
                }

                FilterType.YEAR.title -> {
                    yearList = options.mapIndexed { index, element ->
                        SearchYear(element.text(), ignore = index == 0)
                    }
                }

                FilterType.REGION.title -> {
                    regionList = options.mapIndexed { index, element ->
                        SearchRegion(element.text(), ignore = index == 0)
                    }
                }

                FilterType.CLASS.title -> {
                    classList = options.mapIndexed { index, element ->
                        SearchClass(element.text(), ignore = index == 0)
                    }
                }

                else -> {}
            }
        }
        val config = SearchFilterConfig(typeList, classList, yearList, langList, regionList)
        if (config.isEmpty()) {
            return
        }
        preferences.saveSearchFilterConfig(match.id, config, json)
    }

    private fun searchKeywordParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val items = document.select("#searchList li").map {
            SAnime.create().apply {
                val thumbNode = it.select("a.myui-vodlist__thumb")
                url = thumbNode.attr("href")
                thumbnail_url = thumbNode.attr("data-original")
                title = thumbNode.attr("title")
            }
        }
        val nextPageUrl = document.select(".myui-page a:contains(下一页)").attr("href")
        return AnimesPage(items, !response.request.url.toString().endsWith(nextPageUrl))
    }

    private fun keywordQuery(page: Int, query: String): Request {
        val searchUrl = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("index.php/vod/search")
        if (page > 1) {
            searchUrl.addPathSegments("page/$page/wd/$query")
        } else {
            searchUrl.addQueryParameter("wd", query)
        }
        return GET(searchUrl.build())
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            return keywordQuery(page, query)
        }
        val searchUrl = baseUrl.toHttpUrl().newBuilder().addPathSegments("index.php/vod/show")
        val filterPath = filters.flatMap {
            if (it is GroupFilter) {
                it.state
            } else {
                listOf(it)
            }
        }.filterIsInstance<PathFilter>().map { it.selected }.toPath()
        if (filterPath.isEmpty()) {
            searchUrl.addPathSegments(majorSearchTypeSet[0].toPath().removePrefix("/"))
        } else {
            searchUrl.addPathSegments(filterPath)
        }
        if (page > 1) {
            searchUrl.addPathSegments("page/$page")
        }
        return GET(searchUrl.build())
    }

    private fun List<SearchBean>.toFilter(name: String): PathFilter? {
        if (isEmpty()) {
            return null
        }
        return PathFilter(name, toTypedArray())
    }

    override fun getFilterList(): AnimeFilterList {
        val groupFilters = majorSearchTypeSet.map { majorType ->
            val config = preferences.findSearchFilterConfig(majorType.id, json)
            val filters = listOfNotNull(
                config.type.toFilter(FilterType.TYPE.title),
                config.region.toFilter(FilterType.REGION.title),
                config.category.toFilter(FilterType.CLASS.title),
                config.year.toFilter(FilterType.YEAR.title),
                config.lang.toFilter(FilterType.LANG.title),
            )
            GroupFilter(majorType.name, filters)
        }.toTypedArray()
        return AnimeFilterList(
            PathFilter("主分类", majorSearchTypeSet),
            PathFilter(FilterType.SORT.title, searchSortTypeSet),
            AnimeFilter.Header("展开下方与主分类对应分组可进行更多设置"),
            *groupFilters,
        )
    }
}
