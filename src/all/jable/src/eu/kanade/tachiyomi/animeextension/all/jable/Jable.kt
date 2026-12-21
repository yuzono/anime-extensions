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
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class Jable : AniSource() {
    override val supportsLatest: Boolean
        get() = true

    private val preferences by getPreferencesLazy()
    private var tagsUpdated = false

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage(searchUrl("hot", page, popularFilter))

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimesPage(searchUrl("latest-updates", page, latestFilter))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotEmpty()) {
            searchUrl(
                "search",
                page,
                AnimeFilterList(filters.list + defaultSearchFunctionFilter),
                query = query,
            )
        } else {
            val path = filters.list.firstInstanceOrNull<TagFilter>()
                ?.selected?.second?.takeUnless { it.isEmpty() } ?: "hot"
            searchUrl(path, page, AnimeFilterList(filters.list + commonVideoListFuncFilter))
        }
        return fetchAnimesPage(url)
    }

    private suspend fun fetchAnimesPage(url: HttpUrl): AnimesPage {
        val doc = client.get(url).useAsJsoup()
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
            doc.selectFirst(".pagination .page-link.active")?.parent()?.nextElementSibling() != null,
        )
    }

    private fun searchUrl(
        path: String,
        page: Int,
        filters: AnimeFilterList = AnimeFilterList(),
        query: String = "",
    ): HttpUrl {
        val urlBuilder = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments(path)
            .apply { if (query.isNotEmpty()) addPathSegment(query.toSearchSlug()) }
            .addPathSegment("")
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
        return urlBuilder.build()
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchAnimeDetails(anime) else anime,
        episodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    name = "Episode"
                    url = anime.url
                },
            )
        } else {
            episodes
        },
    )

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime {
        val doc = client.get(getAnimeUrl(anime)).useAsJsoup()
        return SAnime.create().apply {
            url = anime.url
            thumbnail_url = anime.thumbnail_url
            val info = doc.select(".info-header")
            title = info.select(".header-left h4").text()
            author = info.select(".header-left .model")
                .joinToString { it.select("span[title]").attr("title") }
            genre = doc.select(".tags a").joinToString { it.text() }
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            status = SAnime.COMPLETED
            description = info.select(".header-right").text()
        }
    }

    // Kept from the legacy flow, where the "Open in WebView" url was the details request url
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl${anime.url}?lang=${lang.toRequestLang()}"

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val doc = client.get("$baseUrl${episode.url}").useAsJsoup()
        val videoUrl = doc.selectFirst("script:containsData(var hlsUrl)")?.data()
            ?.substringAfter("var hlsUrl = '")?.substringBefore("'")
            ?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "Default", headers = headers)).toHosterList()
    }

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
        return savedStr.parseAs<Map<String, String>>()
    }

    private fun SharedPreferences.saveTags(tags: Map<String, String>): Boolean {
        if (tags.isNotEmpty()) {
            edit().putString("${lang}_$PREF_KEY_TAGS", tags.toJsonString()).apply()
            return true
        }
        return false
    }

    // As the site's search form builds it; addPathSegment then encodes the % again, like its encodeURIComponent
    private fun String.toSearchSlug(): String = replace(SPACES_REGEX, "-")
        .replace("?", "")
        .replace("&", "%26")
        .replace("/", "%2F")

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
        private val SPACES_REGEX = Regex(" +")
    }
}
