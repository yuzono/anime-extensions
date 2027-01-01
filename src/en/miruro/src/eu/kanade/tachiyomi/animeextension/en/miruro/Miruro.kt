package eu.kanade.tachiyomi.animeextension.en.miruro

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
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
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

@Source
abstract class Miruro :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val apiUrl: String get() = "$baseUrl/api/v1"

    private val showAdult: Boolean get() = preferences.getBoolean(PREF_ADULT_KEY, PREF_ADULT_DEFAULT)

    /** [allContent] also finds adult titles, which the catalog hides unless asked. */
    private fun apiHeaders(allContent: Boolean = showAdult): Headers = headersBuilder().apply {
        set("Referer", "$baseUrl/")
        if (allContent) set(CONTENT_FILTER_HEADER, "all")
    }.build()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    /** Library entries are keyed by their AniList id; the site's own ids change over time. */
    private val catalogIds = ConcurrentHashMap<String, String>()

    /** Cursor for each page of a listing, keyed by the listing's url and page number. */
    private val cursors = ConcurrentHashMap<String, String>()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(listUrl("-popularity").build(), page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val now = Calendar.getInstance(UTC)
        val to = dayFormat.format(now.time)
        now.add(Calendar.DAY_OF_YEAR, -LATEST_DAYS)
        val from = dayFormat.format(now.time)

        val url = "$apiUrl/schedule".toHttpUrl().newBuilder()
            .addQueryParameter("from", from)
            .addQueryParameter("to", to)
            .addQueryParameter("track", "sub,dub")
            .addQueryParameter("limit", "10000")
            .addQueryParameter("include", "anime")
            .build()
        val schedule = api<ScheduleDto>(url)
        val animeById = schedule.included?.anime.orEmpty().associateBy { it.id }
        val nowMillis = System.currentTimeMillis()

        val animes = schedule.data
            .map { it to airFormat.tryParse(it.airAt) }
            .filter { (_, airAt) -> airAt in 1..nowMillis }
            .sortedByDescending { (_, airAt) -> airAt }
            .map { (entry, _) -> entry.animeId }
            .distinct()
            .mapNotNull { animeById[it]?.toSAnime() }

        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.toHttpUrlOrNull()?.let { url ->
            if (url.host.removePrefix("www.").startsWith("miruro.")) return searchByUrl(url)
        }

        val url = listUrl(filters.sort())
            .apply { if (query.isNotBlank()) addQueryParameter("q", query.trim()) }
            .addFilters(filters)
            .build()
        return browse(url, page)
    }

    private suspend fun searchByUrl(url: HttpUrl): AnimesPage {
        val id = url.pathSegments.getOrNull(1)
            ?.takeIf { url.pathSegments.first() == "watch" && it.isNotEmpty() }
            ?: throw Exception("Unsupported url")
        val anime = SAnime.create().apply { this.url = id }
        val details = fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime
        return AnimesPage(listOf(details), false)
    }

    override fun getFilterList(): AnimeFilterList = buildFilterList()

    private fun listUrl(sort: String): HttpUrl.Builder = "$apiUrl/anime".toHttpUrl().newBuilder()
        .addQueryParameter("limit", PAGE_SIZE.toString())
        .addQueryParameter("sort", sort)

    private suspend fun browse(listUrl: HttpUrl, page: Int): AnimesPage {
        val url = if (page > 1) {
            val cursor = cursors["$listUrl#$page"] ?: return AnimesPage(emptyList(), false)
            listUrl.newBuilder().addQueryParameter("cursor", cursor).build()
        } else {
            listUrl
        }
        val list = api<AnimeListDto>(url)
        val next = list.nextCursor?.takeIf { list.hasMore && it.isNotEmpty() }
        if (next != null) {
            if (cursors.size > MAX_CURSORS) cursors.clear()
            cursors["$listUrl#${page + 1}"] = next
        }
        return AnimesPage(list.data.map { it.toSAnime() }, next != null)
    }

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        return withCatalogId(anime.url) { id ->
            val details = api<AnimeDto>("$apiUrl/anime/$id".toHttpUrl(), allContent = true)
            SAnimeUpdate(
                anime = if (fetchDetails) details.toDetails() else anime,
                episodes = if (fetchEpisodes) fetchEpisodes(anime.url, id, details) else episodes,
            )
        }
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withCatalogId(anime.url) { id ->
        listOf("relations" to "Relations", "recommendations" to "Recommendations").map { (path, name) ->
            val list = api<RelatedListDto>("$apiUrl/anime/$id/$path".toHttpUrl())
            Related(name, list.data.mapNotNull { it.anime?.toSAnime() })
        }
    }

    override fun getAnimeUrl(anime: SAnime): String {
        val id = knownCatalogId(anime.url) ?: return "$baseUrl/search?query=${URLEncoder.encode(anime.title, "UTF-8")}"
        return "$baseUrl/watch/$id"
    }

    private fun AnimeDto.toSAnime(): SAnime {
        val key = anilistId ?: id
        catalogIds[key] = id
        return SAnime.create().apply {
            url = key
            title = displayTitle()
            thumbnail_url = coverUrl ?: bannerUrl
        }
    }

    private fun AnimeDto.toDetails(): SAnime = toSAnime().apply {
        val studioNames = studios.filter { it.isMain }.ifEmpty { studios.filter { it.isAnimationStudio } }
        author = studioNames.joinToString { it.name }.ifEmpty { null }
        genre = genres.joinToString().ifEmpty { null }
        status = when (this@toDetails.status) {
            "RELEASING", "NOT_YET_RELEASED" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "HIATUS" -> SAnime.ON_HIATUS
            "CANCELLED" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@toDetails.description?.let { append(it.stripHtml()).append("\n\n") }
            format?.let { append("Format: ").append(it.replace('_', ' ')).append('\n') }
            if (season != null && seasonYear != null) {
                append("Season: ").append(season.lowercase().replaceFirstChar { it.uppercase() }).append(' ').append(seasonYear).append('\n')
            }
            episodeCount?.let { append("Episodes: ").append(it).append('\n') }
            averageScore?.let { append("Score: ").append(it).append("%\n") }
            val titles = this@toDetails.title
            val otherTitles = listOfNotNull(titles.romaji, titles.english, titles.native)
                .plus(alternateTitles.filter { it.kind == "SYNONYM" }.map { it.value })
                .distinct()
                .filter { it != this@apply.title }
            if (otherTitles.isNotEmpty()) append("\nOther titles:\n").append(otherTitles.joinToString("\n"))
        }.trim()
        initialized = true
    }

    private fun AnimeDto.displayTitle(): String {
        val preferred = when (preferences.getString(PREF_TITLE_KEY, PREF_TITLE_DEFAULT)) {
            "english" -> title.english
            "native" -> title.native
            else -> title.romaji
        }
        return preferred ?: title.romaji ?: title.english ?: title.native!!
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(key: String, id: String, details: AnimeDto): List<SEpisode> {
        val nextEpisode = details.nextAiring?.episodeNumber
        return api<EpisodeListDto>("$apiUrl/anime/$id/episodes?limit=10000".toHttpUrl(), allContent = true).data
            // Specials have no streams, and the next episode is listed before it airs
            .filter { it.kind != "special" && (nextEpisode == null || it.number < nextEpisode) }
            .sortedByDescending { it.number }
            .map { episode ->
                SEpisode.create().apply {
                    url = "$key/${episode.number}"
                    episode_number = episode.number.toFloat()
                    name = buildString {
                        append("Episode ").append(episode.number)
                        val title = episode.title?.takeIf { it.isNotBlank() && it != "Episode ${episode.number}" }
                        if (title != null) append(": ").append(title)
                    }
                    date_upload = dayFormat.tryParse(episode.airedOn)
                    scanlator = when (episode.canonType) {
                        "filler" -> "Filler"
                        "mixed" -> "Mixed canon"
                        else -> null
                    }
                }
            }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (key, number) = episode.keyAndNumber() ?: return baseUrl
        val id = knownCatalogId(key) ?: return baseUrl
        return "$baseUrl/watch/$id?ep=$number"
    }

    private fun SEpisode.keyAndNumber(): Pair<String, String>? {
        // Episodes saved by the old extension kept JSON with the AniList id but not the number
        if (url.startsWith("{")) {
            val anilistId = runCatching { url.parseAs<LegacyEpisodeDto>().anilistId }.getOrNull() ?: return null
            return anilistId.toString() to episode_number.toInt().toString()
        }
        return url.substringBeforeLast('/') to url.substringAfterLast('/')
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (key, number) = episode.keyAndNumber() ?: throw Exception("Refresh the episode list to play this episode")
        val playback = withCatalogId(key) { id ->
            api<PlaybackDto>("$apiUrl/anime/$id/episodes/$number/play".toHttpUrl(), allContent = true)
        }
        val available = playback.tracks
            .filter { track -> track.providers.any { provider -> provider.servers.any { it.streams.isNotEmpty() } } }
            .map { it.track }
        // Load the preferred audio's servers right away, or the first audio there is when it is missing
        val eagerTracks = preferredTracks().filter { it in available }.ifEmpty { available.take(1) }

        return playback.tracks.flatMap { track ->
            track.providers.flatMap { provider ->
                provider.servers.filter { it.streams.isNotEmpty() }.mapIndexed { index, server ->
                    val name = "${providerName(provider.provider)} ${serverName(server.server, index)} (${trackName(track.track)})"
                    val data = HosterDataDto(
                        name = name,
                        headers = server.headers,
                        streams = server.streams,
                        subtitles = provider.subtitles,
                        intro = provider.intro,
                        outro = provider.outro,
                        thumbnails = provider.thumbnails?.vtt,
                    )
                    Hoster(
                        hosterName = name,
                        internalData = data.toJsonString(),
                        lazy = track.track !in eagerTracks,
                    )
                }
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val tracks = preferredTracks().map(::trackName)
        val provider = providerName(preferences.getString(PREF_PROVIDER_KEY, PREF_PROVIDER_DEFAULT)!!)
        return sortedWith(
            compareBy<Hoster> { hoster ->
                tracks.indexOfFirst { hoster.hosterName.endsWith("($it)") }.takeIf { it >= 0 } ?: tracks.size
            }.thenByDescending { it.hosterName.startsWith("$provider ") },
        )
    }

    private fun preferredTracks(): List<String> = when (preferences.getString(PREF_TRACK_KEY, PREF_TRACK_DEFAULT)) {
        "dub" -> listOf("dub")
        "ssub" -> listOf("ssub", "sub")
        else -> listOf("sub", "ssub")
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterDataDto>()
        val streamHeaders = headersBuilder().apply { data.headers.forEach { (name, value) -> set(name, value) } }.build()
        val subtitles = data.subtitles.map { Track(it.file, it.label ?: it.language ?: "Unknown") }
        val timestamps = listOfNotNull(
            data.intro?.toTimeStamp("Intro", ChapterType.Opening),
            data.outro?.toTimeStamp("Outro", ChapterType.Ending),
        )

        return data.streams.flatMap { stream ->
            if (stream.format == "hls") {
                playlistUtils.extractFromHls(
                    playlistUrl = stream.url,
                    referer = data.headers["Referer"] ?: "$baseUrl/",
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    videoNameGen = { quality -> "${data.name} - $quality" },
                    subtitleList = subtitles,
                )
            } else {
                listOf(
                    Video(
                        videoUrl = stream.url,
                        videoTitle = "${data.name} - ${stream.quality ?: "Default"}",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }.map { video ->
            video.copy(timestamps = timestamps, internalData = data.thumbnails.orEmpty())
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality != "0" && it.videoTitle.contains("${quality}p") }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val vtt = video.internalData.toHttpUrlOrNull() ?: return null
        return VideoThumbnails.fromVtt(client.get(vtt, video.headers ?: headers))
    }

    private fun SkipDto.toTimeStamp(name: String, type: ChapterType): TimeStamp? {
        val start = start ?: return null
        val end = end?.takeIf { it > start } ?: return null
        return TimeStamp(start, end, name, type)
    }

    // ============================= Utilities ==============================

    private fun knownCatalogId(key: String): String? = catalogIds[key] ?: key.takeUnless { it.isAnilistId() }

    /** The site's current id for a library key: an AniList id, or a site id from an entry without one. */
    private suspend fun catalogId(key: String): String {
        catalogIds[key]?.let { return it }
        val id = if (key.isAnilistId()) {
            val url = "$apiUrl/anime".toHttpUrl().newBuilder()
                .addQueryParameter("anilist_id_in", key)
                .addQueryParameter("limit", LOOKUP_SIZE.toString())
                .build()
            api<AnimeListDto>(url, allContent = true).data.firstOrNull { key in it.externalIds?.anilist.orEmpty() }?.id
                ?: throw Exception("This anime is no longer on Miruro")
        } else {
            val body = IdentitiesRequestDto(listOf(key)).toJsonRequestBody()
            client.post("$apiUrl/identities", apiHeaders(allContent = true), body).parseCatalog<IdentitiesDto>().data[key]?.animeId ?: key
        }
        catalogIds[key] = id
        return id
    }

    /** Runs [block] with the site's id for [key], looking it up again once if a cached id went stale. */
    private suspend fun <T> withCatalogId(key: String, block: suspend (String) -> T): T {
        val cached = catalogIds[key]
        return try {
            block(cached ?: catalogId(key))
        } catch (e: HttpException) {
            if (cached == null || e.code !in 400..499) throw e
            catalogIds.remove(key, cached)
            block(catalogId(key))
        }
    }

    private fun String.isAnilistId() = isNotEmpty() && all { it.isDigit() }

    private suspend inline fun <reified T> api(url: HttpUrl, allContent: Boolean = showAdult): T = client.get(url, apiHeaders(allContent), CacheControl.FORCE_NETWORK).parseCatalog()

    /** Catalog responses are gzipped JSON XORed with a fixed key, served as octet-stream. */
    private inline fun <reified T> Response.parseCatalog(): T = use {
        val stream = body.byteStream()
        if (body.contentType()?.subtype == "octet-stream") {
            GZIPInputStream(XorInputStream(stream, CATALOG_KEY)).parseAs<T>()
        } else {
            stream.parseAs<T>()
        }
    }

    private class XorInputStream(input: InputStream, private val key: ByteArray) : FilterInputStream(input) {
        private var position = 0L

        override fun read(): Int {
            val byte = super.read()
            if (byte == -1) return -1
            return (byte xor key[(position++ % key.size).toInt()].toInt()) and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            for (i in off until off + count.coerceAtLeast(0)) {
                b[i] = (b[i].toInt() xor key[(position++ % key.size).toInt()].toInt()).toByte()
            }
            return count
        }

        override fun skip(n: Long): Long = throw UnsupportedOperationException()

        override fun markSupported(): Boolean = false
    }

    private fun String.stripHtml(): String = replace(BR_REGEX, "\n").replace(TAG_REGEX, "").trim()

    private fun providerName(provider: String): String = PROVIDER_NAMES[provider] ?: provider.replaceFirstChar { it.uppercase() }

    // Some providers name servers after internal hosts
    private fun serverName(server: String, index: Int): String = if (server.length > MAX_SERVER_NAME) "Server ${index + 1}" else server

    private fun trackName(track: String): String = when (track) {
        "sub" -> "Sub"
        "ssub" -> "Soft Sub"
        "dub" -> "Dub"
        "raw" -> "Raw"
        else -> track.replaceFirstChar { it.uppercase() }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TITLE_KEY,
            default = PREF_TITLE_DEFAULT,
            title = "Title language",
            summary = "%s",
            entries = listOf("Romaji", "English", "Native"),
            entryValues = listOf("romaji", "english", "native"),
        )
        screen.addListPreference(
            key = PREF_TRACK_KEY,
            default = PREF_TRACK_DEFAULT,
            title = "Preferred audio",
            summary = "%s",
            entries = listOf("Sub", "Soft Sub", "Dub"),
            entryValues = listOf("sub", "ssub", "dub"),
        )
        screen.addListPreference(
            key = PREF_PROVIDER_KEY,
            default = PREF_PROVIDER_DEFAULT,
            title = "Preferred provider",
            summary = "%s",
            entries = PROVIDER_NAMES.values.toList(),
            entryValues = PROVIDER_NAMES.keys.toList(),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("Highest available", "1080p", "720p", "480p", "360p"),
            entryValues = listOf("0", "1080", "720", "480", "360"),
        )
        screen.addSwitchPreference(
            key = PREF_ADULT_KEY,
            default = PREF_ADULT_DEFAULT,
            title = "Show adult content",
            summary = "Include 18+ titles in browse and search",
        )
    }

    companion object {
        private val CATALOG_KEY = "miruro/catalog".toByteArray()
        private const val CONTENT_FILTER_HEADER = "X-Miruro-Content-Filter"

        private const val PAGE_SIZE = 18
        private const val LOOKUP_SIZE = 100
        private const val LATEST_DAYS = 7
        private const val MAX_CURSORS = 500
        private const val MAX_SERVER_NAME = 16

        private val UTC = TimeZone.getTimeZone("UTC")
        private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = UTC }
        private val airFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = UTC }

        private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val TAG_REGEX = Regex("""<[^>]+>""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private val PROVIDER_NAMES = mapOf(
            "icarus" to "Icarus",
            "anikoto" to "Anikoto",
            "kickassanime" to "KickAssAnime",
            "animepahe" to "AnimePahe",
            "aniwaves" to "AniWaves",
        )

        private const val PREF_TITLE_KEY = "preferred_title_style"
        private const val PREF_TITLE_DEFAULT = "romaji"
        private const val PREF_TRACK_KEY = "preferred_sub_type"
        private const val PREF_TRACK_DEFAULT = "sub"
        private const val PREF_PROVIDER_KEY = "preferred_stream_provider"
        private const val PREF_PROVIDER_DEFAULT = "icarus"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "0"
        private const val PREF_ADULT_KEY = "include_nsfw"
        private const val PREF_ADULT_DEFAULT = false
    }
}
