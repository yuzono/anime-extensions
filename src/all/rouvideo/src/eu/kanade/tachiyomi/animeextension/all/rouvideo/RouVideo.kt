package eu.kanade.tachiyomi.animeextension.all.rouvideo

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
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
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

    override val streamInterceptors = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = PngStream.isStreamUrl(url) || isPlaylistApiUrl(url)
            override fun intercept(chain: Interceptor.Chain): Response = PngStream.intercept(chain)
        },
    )

    // Redirects to the video's playlist on one of the CDN hosts
    private fun playlistApiUrl(id: String) = "$apiUrl/hls/$id"

    private fun isPlaylistApiUrl(url: HttpUrl): Boolean = url.querySize == 0 &&
        url.pathSegments.let { it.size == 3 && it[0] == "api" && it[1] == "hls" } &&
        isSiteHost(url.host)

    private fun isSiteHost(host: String) = host in MIRROR_HOSTS || host == baseUrl.toHttpUrl().host

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browseVideos(page, SORT_LIKE_KEY)

    private suspend fun browseVideos(page: Int, order: String): AnimesPage {
        fetchTagsListOnce()
        fetchHotSearchOnce()

        val url = videoUrl.toHttpUrl().newBuilder().apply {
            addPathSegment(VIDEO_SLUG)
            addQueryParameter("order", order)
            addQueryParameter("page", page.toString())
        }.build()
        return fetchVideoList(url)
    }

    private suspend fun fetchVideoList(url: HttpUrl): AnimesPage = client.get(url, docHeaders).useAsJsoup().parseVideoList()

    private fun Document.parseVideoList(): AnimesPage = AnimesPage(parseVideoCards(), selectFirst("a[rel=next]") != null)

    private fun Document.parseVideoCards(): List<SAnime> = select("a[href]:has(h3)").mapNotNull { card ->
        val segments = card.absUrl("href").toHttpUrlOrNull()?.pathSegments ?: return@mapNotNull null
        val id = segments.getOrNull(1)?.takeIf { segments.size == 2 && segments[0] == VIDEO_SLUG && it.isNotEmpty() }
            ?: return@mapNotNull null
        SAnime.create().apply {
            url = id
            title = card.selectFirst("h3")?.text()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            thumbnail_url = card.selectFirst("img")?.absUrl("src")
        }
    }.distinctBy { it.url }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browseVideos(page, SORT_LATEST_KEY)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://") || query.startsWith("http://")) {
            val url = query.toHttpUrl()
            if (!isSiteHost(url.host)) {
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
            val video = fetchVideoPage(id).videoObject() ?: return AnimesPage(emptyList(), false)
            return AnimesPage(listOf(video.toDetails(id)), false)
        }

        // Handle direct Tag search from query (no need for tag/hot search fetching)
        if (query.startsWith(PREFIX_TAG)) {
            val tagValue = query.removePrefix(PREFIX_TAG)
            val url = videoUrl.toHttpUrl().newBuilder().apply {
                addPathSegment(CATEGORY_SLUG)
                addPathSegment(tagValue)
                addQueryParameter("page", page.toString())
            }.build()
            return fetchVideoList(url)
        }

        // For other search/browse types, ensure tags and hot searches are fetched
        fetchTagsListOnce()
        fetchHotSearchOnce()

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
                    AnimesPage(client.get(featuredURL, docHeaders).useAsJsoup().parseVideoCards(), false)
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

                // Add category to search query if it's a site category, not "All videos" or "Watching"
                if (!categoryUriPart.isNullOrEmpty() && categoryUriPart != ALL_VIDEOS && categoryUriPart != WATCHING) {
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
                addPathSegment(CATEGORY_SLUG)
                addPathSegment(categoryUri)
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
                    addPathSegment(CATEGORY_SLUG)
                    addPathSegment(tagFilter.toUriPart())
                }
            }

            // Only the hot search filter is active => search for it
            hotSearchFilter?.isEmpty() == false -> {
                addPathSegment("search")
                addQueryParameter("q", hotSearchFilter.toUriPart())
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
    private fun tagsListParse(document: Document): Tags = document.select("a[href]")
        .mapNotNull { link ->
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            url.pathSegments.getOrNull(1)
                ?.takeIf { url.pathSegments.size == 2 && url.pathSegments[0] == CATEGORY_SLUG && url.querySize == 0 && it.isNotEmpty() }
        }
        .distinct()
        .map { Tag(it, it) }
        .toTypedArray()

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

    private suspend fun fetchHotSearchOnce() {
        if (!this::hotSearch.isInitialized) {
            catchingFailures {
                val keywords = client.get("$videoUrl/search", docHeaders).useAsJsoup().let(::hotSearchParse)
                if (keywords.isNotEmpty()) {
                    hotSearch = keywords
                }
            }
        }
    }

    private fun hotSearchParse(document: Document): Set<String> = document.select("a[href]")
        .mapNotNull { link ->
            link.absUrl("href").toHttpUrlOrNull()
                ?.takeIf { it.pathSegments == listOf("search") }
                ?.queryParameter("q")
                ?.takeIf { it.isNotBlank() }
        }
        .toSet()

    // =========================== Anime Details ============================

    private fun animeUrl(id: String) = "$videoUrl/$VIDEO_SLUG/$id"
    override fun getAnimeUrl(anime: SAnime) = animeUrl(anime.url)

    private suspend fun fetchVideoPage(id: String): Document = client.get(animeUrl(id), docHeaders).useAsJsoup()

    private fun Document.videoObject(): RouVideoDto.VideoObject? = select("script[type=application/ld+json]")
        .firstNotNullOfOrNull { script ->
            // Other structured data may mention a VideoObject without being one
            script.data().takeIf { "VideoObject" in it }
                ?.let { data ->
                    try {
                        data.parseAs<RouVideoDto.VideoObject>()
                    } catch (_: SerializationException) {
                        null
                    }
                }
                ?.takeIf { it.type == "VideoObject" }
        }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val video = fetchVideoPage(anime.url).videoObject()
        if (video == null) {
            if (fetchDetails) throw Exception("Video not found")
            return SAnimeUpdate(anime, emptyList())
        }

        val resolution = anime.description?.let { resolutionRegex.find(it) }
            ?.groupValues?.get(1)

        return SAnimeUpdate(
            anime = if (fetchDetails) video.toDetails(anime.url, resolution) else anime,
            episodes = if (fetchEpisodes) listOf(video.toEpisode(anime.url)) else episodes,
        )
    }

    private fun RouVideoDto.VideoObject.toDetails(id: String, resolution: String? = null): SAnime {
        addSavedTags(tags.map { Tag(it, it) }.toSet())

        return toSAnime(id).apply {
            // Only the watching list has the resolution
            if (!resolution.isNullOrBlank()) {
                description = "${resolutionDesc(resolution)}\n$description"
            }
        }
    }

    // =============================== Related ==============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = coroutineScope {
        val related = async {
            catchingFailures { fetchVideoPage(anime.url).parseVideoCards() }.orEmpty()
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
        val playlistUrl = playlistApiUrl(episode.url)
        // The redirect target names the quality: /hls/<id>/<id>-<resolution>/index.png
        val quality = client.get(playlistUrl, headers).use { it.request.url }
            .pathSegments.getOrNull(2)?.substringAfterLast('-')?.toIntOrNull()
        val video = Video(
            videoUrl = playlistUrl,
            videoTitle = quality?.let { "${it}p" } ?: "Video",
            headers = headers,
            resolution = quality,
            internalData = episode.url,
        )
        return listOf(video).toHosterList()
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? = catchingFailures {
        val url = playlistApiUrl(video.internalData).toHttpUrl().newBuilder()
            .addQueryParameter("kind", "thumbs")
            .build()
        VideoThumbnails.fromVtt(client.get(url, headers))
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
