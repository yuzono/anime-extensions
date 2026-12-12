package eu.kanade.tachiyomi.animeextension.all.rouvideo

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoDto.toAnimePage
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.ALL_VIDEOS
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.FEATURED
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.SORT_LATEST_KEY
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.SORT_LIKE_KEY
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.WATCHING
import eu.kanade.tachiyomi.animeextension.all.rouvideo.RouVideoFilter.categories
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.util.Locale

@Source
abstract class RouVideo : AniSource() {

    private val videoUrl: String get() = baseUrl.toHttpUrl().run { "$scheme://$host" }

    private val apiUrl: String get() = "$videoUrl/api"

    override val supportsLatest = true

    override val hasRelatedAnime = true

    override val relatedAnimeBySearch = true

    private val preferences by getPreferencesLazy()

    private val intl = Intl(
        language = Locale.getDefault().language.takeIf { lang == "all" } ?: lang,
        baseLanguage = "en",
        availableLanguages = setOf("en", "zh", "vi"),
        classLoader = this::class.java.classLoader!!,
    )

    // Getters: the mirror can change while the source is loaded
    private val apiHeaders
        get() = headers.newBuilder().apply {
            add("Accept", "application/json, text/plain, */*")
            add("Origin", videoUrl)
            add("Referer", "$videoUrl/")
        }.build()

    private val docHeaders
        get() = headers.newBuilder().apply {
            add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        }.build()

    private val playlistUtils by lazy { PlaylistUtils(client) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browseVideos(page, SORT_LIKE_KEY)

    private suspend fun browseVideos(page: Int, order: String): AnimesPage {
        fetchTagsListOnce()
        if (page == 1) updateHotSearch()

        val url = videoUrl.toHttpUrl().newBuilder().apply {
            addPathSegment(VIDEO_SLUG)
            addQueryParameter("order", order)
            addQueryParameter("page", page.toString())
        }.build()
        return fetchVideoList(url)
    }

    private suspend fun fetchVideoList(url: HttpUrl): AnimesPage = client.get(url, docHeaders).useAsJsoup().parseVideoList()

    private fun Document.parseVideoList(): AnimesPage = nextData()
        ?.parseAs<RouVideoDto.VideoList>()
        ?.props?.pageProps?.toAnimePage()
        ?: AnimesPage(emptyList(), false)

    private fun Document.nextData(): String? = selectFirst("script#__NEXT_DATA__")?.data()

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browseVideos(page, SORT_LATEST_KEY)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host !in MIRROR_HOSTS) {
                throw Exception("Unsupported url")
            }
            val type = url.pathSegments.getOrNull(0)
                ?: throw Exception("Unsupported url")
            val item = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$type:$item", filters)
        }

        // Handle direct ID search (no need for tag/hot search fetching)
        if (query.startsWith(PREFIX_ID)) {
            val id = query.removePrefix(PREFIX_ID)
            val video = fetchVideoPage(id)?.video ?: return AnimesPage(emptyList(), false)
            return AnimesPage(listOf(video.toDetails()), false)
        }

        // Handle direct Tag search from query (no need for tag/hot search fetching)
        if (query.startsWith(PREFIX_TAG)) {
            val tagValue = query.removePrefix(PREFIX_TAG)
            val url = videoUrl.toHttpUrl().newBuilder().apply {
                addPathSegments("$CATEGORY_SLUG/$tagValue")
                addQueryParameter("page", page.toString())
            }.build()
            return fetchVideoList(url)
        }

        // For other search/browse types, ensure tags and hot searches are fetched
        fetchTagsListOnce()
        if (page == 1) updateHotSearch()

        val categoryFilter = filters.firstInstanceOrNull<RouVideoFilter.CategoryFilter>()
        val sortFilter = filters.firstInstanceOrNull<RouVideoFilter.SortFilter>()
        val tagFilter = filters.firstInstanceOrNull<RouVideoFilter.TagFilter>()
        val hotSearchFilter = filters.firstInstanceOrNull<RouVideoFilter.HotSearchFilter>()

        val categoryUriPart = categoryFilter?.toUriPart()

        if (query.isBlank() || categoryUriPart == FEATURED) {
            // Browsing scenarios (no text query)
            return when (categoryUriPart) {
                WATCHING -> fetchWatching()

                FEATURED, null, "" -> { // "Featured", "No category", or "All Categories" -> Show featured content
                    client.get(featuredURL, docHeaders).useAsJsoup().parseFeaturedPage(sortFilter)
                }

                else -> {
                    // Specific category (e.g., "asian") or "All Videos" (ALL_VIDEOS)
                    val url = buildBrowseUrl(page, categoryUriPart, sortFilter, tagFilter, hotSearchFilter)
                    fetchVideoList(url)
                }
            }
        } else {
            // Text search scenario
            val url = videoUrl.toHttpUrl().newBuilder().apply {
                addPathSegment("search")
                addQueryParameter("q", query)

                // Add category to search query if it's a specific one (not null or empty string)
                if (!categoryUriPart.isNullOrEmpty()) {
                    addQueryParameter(CATEGORY_SLUG, categoryUriPart)
                }
                addQueryParameter("page", page.toString())
                // Sort filter is not applied for text search
            }.build()
            return fetchVideoList(url)
        }
    }

    private suspend fun fetchWatching(): AnimesPage = client.get(watchingURL, apiHeaders)
        .parseAs<List<RouVideoDto.Video>>()
        .toAnimePage()

    private fun Document.parseFeaturedPage(sortFilter: RouVideoFilter.SortFilter?): AnimesPage = nextData()
        ?.parseAs<RouVideoDto.HotVideoList>()
        ?.props?.pageProps?.toAnimePage(sortFilter?.toUriPart())
        ?: AnimesPage(emptyList(), false)

    private fun buildBrowseUrl(
        page: Int,
        categoryUri: String?, // Expects specific category (e.g. "asian") or ALL_VIDEOS.
        sortFilter: RouVideoFilter.SortFilter?,
        tagFilter: RouVideoFilter.TagFilter?,
        hotSearchFilter: RouVideoFilter.HotSearchFilter?,
    ): HttpUrl = videoUrl.toHttpUrl().newBuilder().apply {
        when {
            // Specific category (e.g., "asian") is provided
            categoryUri != null && categoryUri != ALL_VIDEOS -> {
                addPathSegments("$CATEGORY_SLUG/$categoryUri")
            }

            // Tag filter is active
            tagFilter?.isEmpty() == false -> {
                if (hotSearchFilter?.isEmpty() == false) {
                    // Hot search filter is active => search within the tag
                    addPathSegment("search")
                    addQueryParameter("q", hotSearchFilter.toUriPart())
                    addQueryParameter(CATEGORY_SLUG, tagFilter.toUriPart())
                } else {
                    // Only tag filter is active => browse by tag
                    addPathSegments("$CATEGORY_SLUG/${tagFilter.toUriPart()}")
                }
            }

            else -> {
                // Default to browsing all videos
                addPathSegment(VIDEO_SLUG)
            }
        }

        // Add sorting and pagination parameters
        sortFilter?.let { addQueryParameter("order", it.toUriPart()) }
        addQueryParameter("page", page.toString())
    }.build()

    private val featuredURL get() = baseUrl
    private val watchingURL get() = "$apiUrl/$VIDEO_SLUG/watching"

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        RouVideoFilter.SortFilter(intl),
        AnimeFilter.Header(intl["sort_filter_note"]),
        RouVideoFilter.CategoryFilter(intl),
        AnimeFilter.Separator(),
        RouVideoFilter.TagFilter(
            intl,
            if (!this::tagsArray.isInitialized && savedTags.isEmpty()) {
                arrayOf(Tag(intl["reset_filter_to_load"], ""))
            } else {
                setOf(Tag(intl["set_video_all_to_filter_tag"], ""))
                    .plus(if (this::tagsArray.isInitialized) tagsArray.toSet() else emptySet())
                    .plus(savedTags.minus(categories(intl)))
                    .toTypedArray()
            },
        ),
        RouVideoFilter.HotSearchFilter(
            intl,
            if (!this::hotSearch.isInitialized || hotSearch.isEmpty()) {
                setOf(Pair(intl["reset_filter_to_load"], ""))
            } else {
                setOf(Pair(intl["set_video_all_to_filter_tag"], ""))
                    .plus(hotSearch.map { it to it })
            },
        ),
    )

    /**
     * Automatically fetched tags from the source to be used in the filters.
     */
    private lateinit var tagsArray: Tags

    /**
     * Fetch the genres from the source to be used in the filters.
     */
    private suspend fun fetchTagsListOnce() {
        if (!this::tagsArray.isInitialized) {
            catchingFailures {
                val tags = client.get("$videoUrl/cat", docHeaders).useAsJsoup().let(::tagsListParse)
                if (tags.isNotEmpty()) {
                    tagsArray = tags
                }
            }
        }
    }

    /**
     * Get the genres from the document.
     */
    private fun tagsListParse(document: Document): Tags = document.nextData()
        ?.parseAs<RouVideoDto.TagList>()
        ?.props?.pageProps?.toTagList()
        ?: emptyArray<Tag>()

    private var savedTags: Set<Tag> = loadTagListFromPreferences()
        set(value) {
            preferences.edit().putStringSet(
                TAG_LIST_PREF,
                value.map { it.first }.toSet(),
            ).apply()
            field = value
        }

    // Details of several videos can load at once
    @Synchronized
    private fun addSavedTags(tags: Set<Tag>) {
        savedTags = savedTags.plus(tags)
    }

    private fun loadTagListFromPreferences(): Set<Tag> = preferences.getStringSet(TAG_LIST_PREF, emptySet())
        ?.mapNotNull { Tag(it, it) }
        ?.toSet()
        ?: emptySet()

    private lateinit var hotSearch: Set<String>

    private suspend fun updateHotSearch() {
        catchingFailures {
            val keywords = client.get("$videoUrl/search", docHeaders).useAsJsoup().let(::hotSearchParse)
            hotSearch = if (!this::hotSearch.isInitialized) {
                keywords
            } else {
                hotSearch.plus(keywords)
            }
        }
    }

    private fun hotSearchParse(document: Document): Set<String> = document.nextData()
        ?.parseAs<RouVideoDto.VideoList>()
        ?.props?.pageProps?.hotSearches
        ?.toSet()
        ?: emptySet()

    // =========================== Anime Details ============================

    private fun animeUrl(id: String) = "$videoUrl/$VIDEO_SLUG/$id"
    override fun getAnimeUrl(anime: SAnime) = animeUrl(anime.url)

    private suspend fun fetchVideoPage(id: String): RouVideoDto.VideoDetails.PropsObject.PagePropsObject? = client.get(animeUrl(id), docHeaders)
        .useAsJsoup()
        .nextData()
        ?.parseAs<RouVideoDto.VideoDetails>()
        ?.props?.pageProps

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val video = fetchVideoPage(anime.url)?.video
        if (video == null) {
            if (fetchDetails) throw Exception("Video not found")
            return SAnimeUpdate(anime, emptyList())
        }

        val resolution = anime.description?.let { resolutionRegex.find(it) }
            ?.groupValues?.get(1)

        return SAnimeUpdate(
            anime = if (fetchDetails) video.toDetails(resolution) else anime,
            episodes = if (fetchEpisodes) listOf(video.toEpisode()) else episodes,
        )
    }

    private fun RouVideoDto.Video.toDetails(resolution: String? = null): SAnime {
        addSavedTags(getTagList())

        return toSAnime()
            .apply {
                // Search & RelatedVideos doesn't have likeCount while AnimeDetails doesn't have resolution
                val resolutionSet = description?.matches(resolutionRegex) ?: false
                if (!resolutionSet && !resolution.isNullOrBlank()) {
                    description = "${resolutionDesc(resolution)}\n$description"
                }
            }
    }

    // =============================== Related ==============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = coroutineScope {
        val related = async {
            catchingFailures { fetchVideoPage(anime.url)?.relatedVideos }.orEmpty().map { it.toSAnime() }
        }
        val watching = async {
            catchingFailures { fetchWatching().animes }.orEmpty()
        }

        listOf(
            Related(intl["related_videos"], related.await()),
            Related(intl["other_watching"], watching.await()),
        ).filter { it.animes.isNotEmpty() }
    }

    // ============================== Episodes ==============================

    override fun getEpisodeUrl(episode: SEpisode) = "$videoUrl/$VIDEO_SLUG/${episode.url}"

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // The site moved the player data into the page; keep the old API as a fallback
        val playlistUrl = catchingFailures { fetchVideoPage(episode.url) }?.ev?.decode()?.videoUrl
            ?: client.get("$apiUrl/$VIDEO_SLUG/${episode.url}", apiHeaders)
                .parseAs<RouVideoDto.VideoData>()
                .video.videoUrl

        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                referer = "$videoUrl/",
            )
        }.toHosterList()
    }

    // ============================= Utilities ==============================

    // runCatching would also swallow the coroutine's cancellation
    private inline fun <T> catchingFailures(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }

    private val resolutionRegex = Regex("""Resolution: (\d+)p""")

    companion object {
        internal fun resolutionDesc(resolution: String) = "Resolution: ${resolution}p"

        private const val VIDEO_SLUG = "v"
        private const val CATEGORY_SLUG = "t"

        private const val TAG_LIST_PREF = "TAG_LIST"

        // The hosts of the mirrors in build.gradle.kts, for links opened from any of them
        private val MIRROR_HOSTS = setOf("rou.video", "rouvb2.xyz")

        const val PREFIX_ID = "$VIDEO_SLUG:"
        const val PREFIX_TAG = "$CATEGORY_SLUG:"
    }
}
