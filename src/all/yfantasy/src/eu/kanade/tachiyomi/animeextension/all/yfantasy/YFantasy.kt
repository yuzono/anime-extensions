package eu.kanade.tachiyomi.animeextension.all.yfantasy

import android.util.Log
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class YFantasy :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val feedUrl: String get() = "$baseUrl/api/videos/feed"

    /** The API and the video CDN only answer requests referred from the site. */
    override fun headersBuilder() = super.headersBuilder()
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    /** The feed is ranked by the site's recommendations. */
    override suspend fun getPopularAnime(page: Int): AnimesPage = getFeed().toAnimesPage()

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getFeed()
        .sortedByDescending { it.publishedAt }
        .toAnimesPage()

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) {
            val random = filters.firstInstanceOrNull<RandomFilter>()?.state == true

            return if (random) getRandomFeed().toAnimesPage() else AnimesPage(emptyList(), false)
        }

        return getFeed()
            .filter { entry ->
                entry.displayTitle.contains(query, ignoreCase = true) ||
                    entry.collection?.name?.contains(query, ignoreCase = true) == true
            }
            .toAnimesPage()
    }

    // =============================== Filters ==============================

    class RandomFilter : AnimeFilter.CheckBox("Random", false)

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search by title or collection, or leave it empty and tick Random"),
        RandomFilter(),
    )

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/en?video=${anime.url}"

    /**
     * The feed covers every published video. The catalog also keeps videos taken down from the
     * site and is the only source that knows which segments a guest can unlock.
     */
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val details = if (fetchDetails) getDetails(anime) else anime
        val newEpisodes = if (fetchEpisodes) getEpisodes(anime) else episodes

        return SAnimeUpdate(details, newEpisodes)
    }

    private suspend fun getDetails(anime: SAnime): SAnime = getFeedOrNull()?.firstOrNull { it.id == anime.url }?.toSAnime()
        ?: getCatalogEntry(anime.url)?.toSAnime()
            // Thumbnails are signed urls the catalog cannot keep
            ?.apply { thumbnail_url = anime.thumbnail_url }
        ?: throw Exception("Video ${anime.url} not found")

    /** The feed, which can be slow, is only asked for a video the catalog does not have yet. */
    private suspend fun getEpisodes(anime: SAnime): List<SEpisode> {
        val segments = getCatalogEntryOrNull(anime.url)?.segments
            ?: getFeed().firstOrNull { it.id == anime.url }?.segments
            ?: throw Exception("Video ${anime.url} not found")

        return segments.sortedByDescending { it.segmentIndex }.map { it.toSEpisode() }
    }

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true

    /** The other parts of the video's collection, then the videos that share the most tags. */
    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val feed = getFeed()
        val entry = feed.firstOrNull { it.id == anime.url }
        // The feed tells which videos belong to a collection, saving a request for the rest
        val collectionDto = if (entry == null || entry.collection != null) getCollection(anime.url) else null
        val collectionItems = collectionDto?.items.orEmpty()
            .filterNot { it.videoId == anime.url }
            .sortedBy { it.episodeNumber ?: Int.MAX_VALUE }
        val collectionIds = collectionItems.mapTo(HashSet()) { it.videoId }

        val tags = entry?.tags?.toSet().orEmpty()
        val similar = feed.asSequence()
            .filterNot { it.id == anime.url || it.id in collectionIds }
            .map { other -> other to other.tags.count(tags::contains) }
            .filter { (_, shared) -> shared > 0 }
            .sortedByDescending { (_, shared) -> shared }
            .take(MAX_RELATED_ENTRIES)
            .map { (other, _) -> other.toSAnime() }
            .toList()

        return listOfNotNull(
            collectionDto?.takeIf { collectionItems.isNotEmpty() }
                ?.let { Related(it.name, collectionItems.map { item -> item.toSAnime() }) },
            similar.takeIf { it.isNotEmpty() }?.let { Related("Similar", it) },
        )
    }

    private suspend fun getCollection(videoId: String): CollectionDto? = try {
        val response = client.get("$baseUrl/api/videos/$videoId/collection", ensureSuccess = false)
        if (response.isSuccessful) {
            response.parseAs<CollectionDto>()
        } else {
            // 404 VIDEO_COLLECTION_NOT_FOUND for a video outside any collection
            response.close()
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Could not read the collection of $videoId", e)
        null
    }

    // ============================== Episodes ==============================

    override fun getEpisodeUrl(episode: SEpisode): String = if (episode.isLegacy) {
        "$baseUrl/en"
    } else {
        "$baseUrl/en?video=${episode.url.substringBefore(SEGMENT_SEPARATOR)}"
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // Their stream urls have expired
        if (episode.isLegacy) throw Exception("Refresh the episode list to play this episode")

        val segment = resolveSegment(episode.url) ?: return emptyList()
        val playlistUrl = segment.signedUrl ?: return emptyList()

        val fallbackVideo = segment.fallbackUrl?.let {
            Video(videoUrl = it, videoTitle = "Fallback - 720p", headers = headers)
        }

        return listOf(
            Hoster(
                hosterName = "CDN",
                videoList = getRenditionVideos(playlistUrl, segment.speechLanguage) + listOfNotNull(fallbackVideo),
            ),
        )
    }

    /**
     * Finds the segment with a freshly signed stream url: the feed signs the public one, while a
     * hidden one takes a guest session, unless the catalog already knows a guest cannot unlock it.
     */
    private suspend fun resolveSegment(segmentId: String): SegmentDto? {
        val videoId = segmentId.substringBefore(SEGMENT_SEPARATOR)

        if (segmentId == segmentId(videoId, 0)) {
            getFeedOrNull()?.firstOrNull { it.id == videoId }
                ?.publicSegment
                ?.takeIf { it.signedUrl != null }
                ?.let { return it }
        }

        val isLocked = getCatalogEntryOrNull(videoId)?.segments?.firstOrNull { it.id == segmentId }?.isLocked
        if (isLocked == true) return null

        return getGuestSession(videoId).segments
            .firstOrNull { it.id == segmentId && it.signedUrl != null }
    }

    /**
     * Offers every video rendition paired with a single audio rendition, rather than the master
     * playlist or one video with the other languages as external tracks. The player's FFmpeg
     * cannot seek a freshly opened fMP4 HLS playlist past its first segment, so the master's
     * late audio refill drops the buffered video, and switching to an external audio track
     * mid-playback yields no sound. A language is picked by switching video instead.
     */
    private suspend fun getRenditionVideos(playlistUrl: String, speechLanguage: String?): List<Video> {
        val masterUrl = playlistUrl.toHttpUrl()
        val masterVideo = Video(videoUrl = playlistUrl, videoTitle = "Auto", headers = headers)

        val lines = try {
            client.get(masterUrl, headers).use { it.body.string() }.lines()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not read the master playlist $masterUrl", e)
            return listOf(masterVideo)
        }

        val audioAttributes = lines
            .filter { it.startsWith(MEDIA_TAG) }
            .map { it.hlsAttributes() }
            .filter { it["TYPE"] == "AUDIO" && it["URI"] != null }

        val originalLanguage = speechLanguage?.primaryLanguage()
        val audios = audioAttributes.map { attributes ->
            val language = attributes["LANGUAGE"]?.primaryLanguage()
            val isOriginal = when {
                originalLanguage != null -> language == originalLanguage
                else -> attributes["DEFAULT"] == "YES" || audioAttributes.size == 1
            }

            Audio(
                url = masterUrl.resolve(attributes["URI"]!!).toString(),
                language = language,
                name = language?.toLanguageName() ?: attributes["NAME"].orEmpty(),
                isOriginal = isOriginal,
            )
        }

        val renditions = lines.withIndex()
            .filter { (_, line) -> line.startsWith(STREAM_INF_TAG) }
            .mapNotNull { (index, line) ->
                val uri = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    ?: return@mapNotNull null
                val attributes = line.hlsAttributes()
                val codecs = attributes["CODECS"].orEmpty()

                Rendition(
                    url = masterUrl.resolve(uri).toString(),
                    encoding = if ("hvc1" in codecs || "hev1" in codecs) ENCODING_HEVC else ENCODING_H264,
                    quality = attributes["RESOLUTION"]
                        ?.split("x")
                        ?.mapNotNull(String::toIntOrNull)
                        ?.minOrNull(),
                )
            }

        val encoding = preferredEncoding
        val quality = preferredQuality.toIntOrNull()
        val language = preferredAudioLanguage

        val pairs = renditions.flatMap { rendition ->
            audios.ifEmpty { listOf(null) }.map { audio -> rendition to audio }
        }

        val singleAudioVideos = pairs
            .sortedWith(
                compareByDescending<Pair<Rendition, Audio?>> { (rendition, _) -> rendition.encoding == encoding }
                    .thenByDescending { (rendition, _) -> rendition.quality == quality }
                    .thenByDescending { (_, audio) -> audio.matches(language) }
                    .thenByDescending { (rendition, _) -> rendition.quality ?: 0 }
                    .thenByDescending { (_, audio) -> audio?.isOriginal == true },
            )
            .map { (rendition, audio) ->
                Video(
                    videoUrl = rendition.url,
                    videoTitle = rendition.title + audio?.let { " - ${it.label}" }.orEmpty(),
                    headers = headers,
                    preferred = rendition.encoding == encoding &&
                        rendition.quality == quality &&
                        audio.matches(language),
                    audioTracks = listOfNotNull(audio?.toTrack()),
                )
            }

        // Every language in one video, mostly for downloads: the preferred language comes
        // first, as it is the track selected when the player has no language preference.
        val allAudioTracks = audios
            .sortedWith(compareByDescending<Audio> { it.matches(language) }.thenByDescending { it.isOriginal })
            .map { it.toTrack() }

        val allAudioVideos = if (audios.size < 2) {
            emptyList()
        } else {
            renditions
                .sortedWith(
                    compareByDescending<Rendition> { it.encoding == encoding }
                        .thenByDescending { it.quality == quality }
                        .thenByDescending { it.quality ?: 0 },
                )
                .map { rendition ->
                    Video(
                        videoUrl = rendition.url,
                        videoTitle = "${rendition.title} - All audio",
                        headers = headers,
                        audioTracks = allAudioTracks,
                    )
                }
        }

        return (singleAudioVideos + allAudioVideos).ifEmpty { listOf(masterVideo) }
    }

    private class Rendition(val url: String, val encoding: String, val quality: Int?) {
        val title: String
            get() = encoding + quality?.let { " ${it}p" }.orEmpty()
    }

    private class Audio(val url: String, val language: String?, val name: String, val isOriginal: Boolean) {
        val label: String
            get() = if (isOriginal) "$name (Original)" else name

        fun toTrack() = Track(url, label)
    }

    /** A missing audio rendition matches any preference, as there is nothing to choose from. */
    private fun Audio?.matches(preference: String): Boolean = when {
        this == null -> true
        preference == AUDIO_ORIGINAL -> isOriginal
        else -> language == preference
    }

    private fun String.primaryLanguage(): String = substringBefore("-").lowercase()

    private fun String.hlsAttributes(): Map<String, String> = HLS_ATTRIBUTE_REGEX
        .findAll(substringAfter(":"))
        .associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }

    // ============================= Utilities ==============================

    private val guestSession by lazy { GuestSession(client, headers, baseUrl) }

    private val feedMutex = Mutex()

    private var feedCache: Pair<Long, List<FeedItemDto>>? = null

    private val guestSessionLocks = ConcurrentHashMap<String, Mutex>()

    private val guestSessions = ConcurrentHashMap<String, Pair<Long, AnimeDto>>()

    /** The catalog is a GitHub file, which the client's HTTP cache keeps for a few minutes. */
    private suspend fun getCatalog(): List<AnimeDto> = client.get(CATALOG_URL, headers).parseAs()

    private suspend fun getCatalogEntry(videoId: String): AnimeDto? = getCatalog().firstOrNull { it.videoId == videoId }

    /** For what the feed can stand in for, so that the site keeps working while GitHub is down. */
    private suspend fun getCatalogEntryOrNull(videoId: String): AnimeDto? = try {
        getCatalogEntry(videoId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Could not read the catalog", e)
        null
    }

    /**
     * Every published video, kept briefly in memory since the response must not be cached: its
     * signed urls stay valid for hours, while browsing asks for it on every screen.
     */
    private suspend fun getFeed(): List<FeedItemDto> = feedMutex.withLock {
        val now = System.currentTimeMillis()
        feedCache?.takeIf { (loadedAt, _) -> now - loadedAt < FEED_CACHE_MILLIS }?.second
            ?: run {
                val url = feedUrl.toHttpUrl().newBuilder()
                    .addQueryParameter("limit", FEED_LIMIT.toString())
                    .addQueryParameter("language", "en")
                    .build()

                client.get(url, headers).parseAs<FeedDto>().items
                    .also { feedCache = now to it }
            }
    }

    /** The guest session also signs the public segment, should the feed fail. */
    private suspend fun getFeedOrNull(): List<FeedItemDto>? = try {
        getFeed()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Could not read the feed", e)
        null
    }

    private suspend fun getRandomFeed(): List<FeedItemDto> {
        val url = feedUrl.toHttpUrl().newBuilder()
            .addQueryParameter("shuffleTop", "1")
            .build()

        return client.get(url, headers).parseAs<FeedDto>().items
    }

    /**
     * Every guest registration is rate limited, so a video's session serves all its episodes.
     * Locked per video, as the flow takes a while and other videos need not wait for it.
     */
    private suspend fun getGuestSession(videoId: String): AnimeDto = guestSessionLocks.getOrPut(videoId) { Mutex() }.withLock {
        val now = System.currentTimeMillis()
        guestSessions[videoId]?.takeIf { (loadedAt, _) -> now - loadedAt < SESSION_CACHE_MILLIS }?.second
            ?: guestSession.getSession(videoId).also { guestSessions[videoId] = now to it }
    }

    /** Episodes listed before the stream urls were signed stored them as their url. */
    private val SEpisode.isLegacy: Boolean
        get() = url.startsWith("http")

    private fun List<FeedItemDto>.toAnimesPage() = AnimesPage(map { it.toSAnime() }, false)

    // ============================ Preferences =============================

    private val preferredEncoding: String
        get() = preferences.getString(PREF_ENCODING_KEY, ENCODING_HEVC)!!

    private val preferredQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    private val preferredAudioLanguage: String
        get() = preferences.getString(PREF_AUDIO_KEY, AUDIO_ORIGINAL)!!

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_ENCODING_KEY,
            default = ENCODING_HEVC,
            title = "Preferred video encoding",
            summary = "%s",
            entries = listOf(ENCODING_HEVC, ENCODING_H264),
            entryValues = listOf(ENCODING_HEVC, ENCODING_H264),
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred video quality",
            summary = "%s",
            entries = PREF_QUALITY_VALUES.map { "${it}p" },
            entryValues = PREF_QUALITY_VALUES,
        )

        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = AUDIO_ORIGINAL,
            title = "Preferred audio language",
            summary = "%s",
            entries = listOf("Original") + AUDIO_LANGUAGES.map { it.toLanguageName() },
            entryValues = listOf(AUDIO_ORIGINAL) + AUDIO_LANGUAGES,
        )
    }

    companion object {
        private const val CATALOG_URL =
            "https://raw.githubusercontent.com/baka-bon/truyen/refs/heads/master/yfantasy.json"

        /** The feed has no pagination: a limit well above the number of videos returns them all. */
        private const val FEED_LIMIT = 1000
        private const val FEED_CACHE_MILLIS = 5 * 60 * 1000L
        private const val SESSION_CACHE_MILLIS = 60 * 60 * 1000L
        private const val MAX_RELATED_ENTRIES = 20
        private const val SEGMENT_SEPARATOR = "_segment_"

        private const val LOG_TAG = "YFantasy"
        private const val MEDIA_TAG = "#EXT-X-MEDIA:"
        private const val STREAM_INF_TAG = "#EXT-X-STREAM-INF:"
        private val HLS_ATTRIBUTE_REGEX = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

        private const val ENCODING_HEVC = "HEVC"
        private const val ENCODING_H264 = "H.264"
        private const val AUDIO_ORIGINAL = "original"
        private val AUDIO_LANGUAGES = listOf("en", "zh", "ja", "ko", "es", "ms", "pt", "th", "vi")

        private const val PREF_ENCODING_KEY = "pref_video_encoding"
        private const val PREF_QUALITY_KEY = "pref_video_quality"
        private const val PREF_QUALITY_DEFAULT = "720"
        private val PREF_QUALITY_VALUES = listOf("720", "480")
        private const val PREF_AUDIO_KEY = "pref_audio_language"
    }
}
