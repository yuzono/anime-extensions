package eu.kanade.tachiyomi.animeextension.pt.animesfhd

import android.content.SharedPreferences
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.HlsVariant
import aniyomi.lib.playlistutils.parseHlsMasterPlaylist
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class AnimesFHD :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    /**
     * Playlist requests tell the server that the player reads HLS with Matroska segments, so
     * AV1 streams (up to 1080p) are listed in a form mpv seeks in correctly.
     */
    private val playlistHeaders by lazy { headers.newBuilder().add("X-Hls-Matroska", "1").build() }

    private val preferences: SharedPreferences by getPreferencesLazy()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Qualidade preferida",
            summary = "%s",
            entries = listOf("Automática (pelo aparelho)", "1080p", "720p", "480p"),
            entryValues = listOf(PREF_QUALITY_DEFAULT, "1080", "720", "480"),
        )
    }

    // ============================== Catalog ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = seriesList(page, "popular")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = seriesList(page, "new_episodes")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = seriesList(page, "popular", query.trim(), filters)

    override fun getFilterList(): AnimeFilterList = AnimesFHDFilters.list()

    private suspend fun seriesList(page: Int, sort: String, query: String = "", filters: AnimeFilterList = AnimeFilterList()): AnimesPage {
        val url = "$baseUrl/api/series".toHttpUrl().newBuilder()
            .addQueryParameter("pagination", "1")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PAGE_SIZE.toString())
        // Searches send no "sort", so the API ranks results by relevance (as the site search does),
        // unless another order is picked in the filters.
        val order = filters.firstInstanceOrNull<AnimesFHDFilters.Sort>()?.takeUnless { it.isDefault }?.value
        if (query.isNotBlank()) {
            url.addQueryParameter("q", query)
            order?.let { url.addQueryParameter("sort", it) }
        } else {
            url.addQueryParameter("sort", order ?: sort)
        }
        when (filters.firstInstanceOrNull<AnimesFHDFilters.Catalog>()?.state) {
            1 -> url.addQueryParameter("cat", "filme")
            0 -> if (query.isBlank()) url.addQueryParameter("format", "series")
        }
        filters.firstInstanceOrNull<AnimesFHDFilters.Audio>()?.value?.takeIf { it.isNotEmpty() }?.let { url.addQueryParameter("audio", it) }
        filters.firstInstanceOrNull<AnimesFHDFilters.Genre>()?.value?.takeIf { it.isNotEmpty() }?.let { url.addQueryParameter("gen", it) }
        filters.firstInstanceOrNull<AnimesFHDFilters.Status>()?.value?.takeIf { it.isNotEmpty() }?.let { url.addQueryParameter("status", it) }
        filters.firstInstanceOrNull<AnimesFHDFilters.Year>()?.value?.takeIf { it.isNotEmpty() }?.let { url.addQueryParameter("year", it) }
        val dto = client.get(url.build().toString(), headers).parseAs<SeriesPageDto>()
        return AnimesPage(dto.series.map { it.toSAnime() }, dto.hasMore)
    }

    // ============================== Details ===============================

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/serie/${anime.url}"

    /** Details and episodes are fetched only when asked: Anikku requests them separately. */
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val details = if (fetchDetails) seriesDetail(anime.url).let { it.series.toSAnime(it.seo?.heading) } else anime
        val episodeList = if (fetchEpisodes) fetchEpisodes(anime.url) else episodes
        return SAnimeUpdate(details, episodeList)
    }

    private suspend fun seriesDetail(seriesId: String): SeriesDetailDto = client.get("$baseUrl/api/series/$seriesId?per_page=1", headers).parseAs()

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    /** The site's other seasons and audio versions of this title, then the rest of its franchise. */
    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val dto = seriesDetail(anime.url)
        val current = anime.url
        val versions = dto.versions
            .filter { it.seriesId.toString() != current }
            .map { it.toSAnime() }
        val franchise = dto.collection
            .filter { it.id.toString() != current }
            .map { it.toSAnime() }
        return listOfNotNull(
            versions.takeIf { it.isNotEmpty() }?.let { Related("Temporadas e versões", it) },
            franchise.takeIf { it.isNotEmpty() }?.let { Related("Da mesma franquia", it) },
        )
    }

    // ============================== Episodes ==============================

    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/episod/${episode.url}"

    /**
     * Fetches every episode page of the series. If the result has fewer episodes than the
     * count reported by the API (an episode was added while paging, shifting the offsets),
     * the listing is read once more and both passes are merged.
     */
    private suspend fun fetchEpisodes(seriesId: String): List<SEpisode> {
        val episodes = LinkedHashMap<Long, EpisodeDto>()
        var attempts = 0
        do {
            val expected = fetchEpisodePages(seriesId, episodes)
            attempts++
        } while (expected != null && episodes.size < expected && attempts < MAX_LISTING_ATTEMPTS)

        val dateFormats = DATE_PATTERNS.map { pattern ->
            SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        }

        return episodes.values
            .sortedByDescending { it.episodeNumber }
            .map { ep ->
                SEpisode.create().apply {
                    url = ep.id.toString()
                    episode_number = ep.episodeNumber
                    val number = ep.episodeNumber.toString().removeSuffix(".0")
                    name = listOf(ep.tmdbTitle, ep.title).firstOrNull { !it.isNullOrBlank() && !PLACEHOLDER_TITLE.matches(it.trim()) }
                        ?.let { "Episódio $number - ${it.trim()}" }
                        ?: "Episódio $number"
                    // A small TMDB still is enough for the list; the original size is several megabytes.
                    preview_url = ep.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { absolute(it).replace("/t/p/original/", "/t/p/w300/") }
                    summary = ep.description?.trim()?.takeIf { it.isNotEmpty() && !PLACEHOLDER_SUMMARY.equals(it, ignoreCase = true) }
                    date_upload = parseDate(ep.airedAt, dateFormats).takeIf { it != 0L }
                        ?: parseDate(ep.createdAt, dateFormats)
                }
            }
    }

    /**
     * Reads pages until the API reports no more results, adding them to [into]. Stops early only
     * if a page repeats episodes already read in this pass, so a misbehaving API cannot loop forever.
     * Returns the episode count reported by the API, if any.
     */
    private suspend fun fetchEpisodePages(seriesId: String, into: MutableMap<Long, EpisodeDto>): Int? {
        val seenInPass = HashSet<Long>()
        var expected: Int? = null
        var page = 1
        do {
            val url = "$baseUrl/api/series/$seriesId?page=$page&per_page=$EPISODES_PAGE_SIZE"
            val dto = client.get(url, headers).parseAs<SeriesDetailDto>()
            if (expected == null) expected = dto.episodeCount
            val newInPass = dto.episodes.count { seenInPass.add(it.id) }
            dto.episodes.forEach { into.putIfAbsent(it.id, it) }
            page++
        } while (dto.hasMore && newInPass > 0)
        return expected
    }

    /**
     * Parses the dates sent by the API ("2025-03-01T12:00:00Z", "2025-03-01 12:00:00" or
     * "2025-03-01"). The formatters are created per call, so they are never shared between threads.
     */
    private fun parseDate(date: String?, formats: List<SimpleDateFormat>): Long {
        val value = date?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
        return formats.firstNotNullOfOrNull { format -> format.tryParse(value).takeIf { it != 0L } } ?: 0L
    }

    // ============================== Videos ================================

    /**
     * Returns a single hoster with the episode's direct video sources and their subtitles. An HLS
     * source with several qualities becomes one video per quality, ordered by [sortQualities].
     */
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val dto = client.get("$baseUrl/api/episodes/${episode.url}", headers)
            .parseAs<EpisodeDetailDto>()

        val episodeSubtitle = dto.episode.subtitleUrl?.takeIf { it.isNotBlank() }
        val playable = dto.sources.filter { it.nativeVideo && it.url.isNotBlank() }
        val (extra, timestamps) = coroutineScope {
            val extra = async { extraSource(dto) }
            val skip = async { skipTimestamps(episode.url) }
            extra.await() to skip.await()
        }
        val sources = playable + listOfNotNull(
            extra?.let { SourceDto(label = "Player ${playable.size + 1}", url = it.url, audio = "legendado", nativeVideo = true, subtitleUrl = it.subtitleUrl) },
        )

        val videos = sources
            .parallelMap { source ->
                // The player's own subtitle first; otherwise the episode subtitle.
                val subtitles = (source.subtitleUrl?.takeIf { it.isNotBlank() } ?: episodeSubtitle)
                    ?.let { listOf(Track(absolute(it), "Português")) }
                    ?: emptyList()
                val title = listOfNotNull(
                    source.label?.takeIf { it.isNotBlank() } ?: "Player",
                    source.audio?.replaceFirstChar { it.uppercase() },
                ).joinToString(" - ")
                val url = absolute(source.url)
                val qualities = if (".m3u8" in url) qualityVariants(url) else null
                qualities?.map { (label, variant) ->
                    Video(videoUrl = variant.url, videoTitle = "$title - $label", headers = headers, subtitleTracks = subtitles, timestamps = timestamps)
                } ?: listOf(Video(videoUrl = url, videoTitle = title, headers = headers, subtitleTracks = subtitles, timestamps = timestamps))
            }
            .flatten()

        if (videos.isEmpty()) return emptyList()
        return listOf(Hoster(hosterUrl = "", hosterName = "AnimesFHD", videoList = videos))
    }

    /**
     * The site's extra subtitled player, asked on demand like the episode page does: only for
     * subtitled episodes with a MyAnimeList identity, and only when it has a Brazilian Portuguese track.
     */
    private suspend fun extraSource(dto: EpisodeDetailDto): ExtraSourceDto? {
        val mal = dto.episode.mal?.takeIf { it.id > 0 && it.episode > 0 } ?: return null
        val subtitled = dto.sources.any { (it.audio ?: "legendado") == "legendado" } ||
            (dto.sources.isEmpty() && dto.episode.seriesCategory != "dublado")
        if (!subtitled) return null
        return runCatching {
            client.get("$baseUrl/api/v/s18?mal=${mal.id}&ep=${mal.episode}", headers).parseAs<ExtraSourceDto>()
        }.getOrNull()?.takeIf { it.available && it.url.startsWith("/api/v/s18?") }
    }

    /** Opening and ending as video chapters, so the player offers to skip them. */
    private suspend fun skipTimestamps(episodeId: String): List<TimeStamp> = runCatching {
        val skip = client.get("$baseUrl/api/episodes/$episodeId/skip", headers).parseAs<SkipDto>()
        listOfNotNull(
            skip.intro?.takeIf { it.end > it.start }?.let { TimeStamp(it.start, it.end, "Abertura", ChapterType.Opening) },
            skip.outro?.takeIf { it.end > it.start }?.let { TimeStamp(it.start, it.end, "Encerramento", ChapterType.Ending) },
        )
    }.getOrDefault(emptyList())

    /**
     * Splits an HLS master playlist into its qualities, labelled like "1080p". Returns null when it
     * has a single quality, alternative audio or subtitle renditions, or cannot be read; the
     * playlist is then played as it is, requested without [playlistHeaders].
     */
    private suspend fun qualityVariants(url: String): List<Pair<String, HlsVariant>>? {
        val master = fetchPlaylist(url) ?: fetchPlaylist(url) ?: return null
        val variants = parseHlsMasterPlaylist(url, master)
            ?.takeIf { list -> list.size > 1 && list.all { it.audioTracks.isEmpty() && it.subtitleTracks.isEmpty() } }
            ?: return null
        val heights = variants.groupingBy { it.height }.eachCount()
        return sortQualities(variants).map { variant ->
            val label = if (variant.height > 0) "${variant.height}p" else "Auto"
            // Two variants of the same height: the H.264 one plays on any device.
            (if (heights.getValue(variant.height) > 1 && !variant.isAv1) "$label (compatível)" else label) to variant
        }
    }

    private suspend fun fetchPlaylist(url: String): String? = runCatching { client.get(url, playlistHeaders).use { it.body.string() } }.getOrNull()

    /**
     * The preferred quality first. "Automatic" picks the highest quality on devices that decode AV1
     * in hardware, and the H.264 stream elsewhere, since software AV1 decoding can stutter.
     */
    private fun sortQualities(variants: List<HlsVariant>): List<HlsVariant> {
        val preferred = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val av1 = hasAv1Hardware
        val target = preferred.toIntOrNull()
            ?: (if (av1) null else variants.filter { !it.isAv1 }.maxOfOrNull { it.height })
            ?: variants.maxOf { it.height }
        return variants.sortedWith(
            compareByDescending<HlsVariant> { it.height == target }
                .thenByDescending { it.isAv1 == av1 }
                .thenByDescending { it.height },
        )
    }

    private val HlsVariant.height: Int
        get() = attributes["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: 0

    private val HlsVariant.isAv1: Boolean
        get() = attributes["CODECS"].orEmpty().contains("av01")

    /** Whether the device has a hardware AV1 decoder. */
    private val hasAv1Hardware: Boolean by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals("video/av01", ignoreCase = true) } && info.isHardware()
            }
        }.getOrDefault(false)
    }

    private fun MediaCodecInfo.isHardware(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        isHardwareAccelerated
    } else {
        name.lowercase().let { !it.startsWith("omx.google.") && !it.startsWith("c2.android.") && !it.startsWith("c2.google.") }
    }

    /** The videos are already resolved in [fetchHosterList]. */
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    /** Resolves absolute, protocol-relative ("//cdn/...") and relative URLs against [baseUrl]. */
    private fun absolute(url: String): String = baseUrlHttp.resolve(url.trim())?.toString() ?: url

    private val baseUrlHttp by lazy { "$baseUrl/".toHttpUrl() }

    companion object {
        private const val PAGE_SIZE = 24
        private const val EPISODES_PAGE_SIZE = 200
        private const val MAX_LISTING_ATTEMPTS = 2

        /** Titles and synopses the catalog shows while the real ones are not known yet. */
        private val PLACEHOLDER_TITLE = Regex("""^Epis[oó]dio\s*\d+(?:[.,]\d+)?$""", RegexOption.IGNORE_CASE)
        private const val PLACEHOLDER_SUMMARY = "Sem sinopse até o momento"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "auto"

        private val DATE_PATTERNS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSX",
            "yyyy-MM-dd'T'HH:mm:ssX",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd",
        )
    }
}
