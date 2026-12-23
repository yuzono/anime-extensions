package eu.kanade.tachiyomi.animeextension.en.animex

import androidx.preference.PreferenceScreen
import aniyomi.lib.megaplayextractor.MegaPlayExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.graphQLBody
import keiyoushi.utils.parseAs
import keiyoushi.utils.parseGraphQLAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Animex :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val isAnidap get() = baseUrl.toHttpUrl().host == ANIDAP_HOST

    private val graphqlUrl get() = if (isAnidap) "https://graphql.anidap.lol" else "https://graphql.animex.one"

    private val restUrl get() = if (isAnidap) "https://chad.anidap.lol/rest/api" else "https://pp.animex.one/rest/api"

    // More than 30 requests in a minute get the GraphQL host to refuse everything for 5 minutes
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4, 10.seconds) { it.host.startsWith("graphql.") }
        .rateLimit(4) { it.encodedPath.startsWith("/rest/api/") }
        .rateLimit(2, 2.seconds) { it.host == VidcloudExtractor.GATEWAY_HOST }

    override val streamInterceptors: List<StreamInterceptor> = listOf(SubtitleInterceptor())

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = catalog(page, sort = SortDto("POPULARITY", "DESC"))

    override suspend fun getLatestUpdates(page: Int) = client.get("$graphqlUrl/api/recent?page=$page").parseAs<RecentDto>().toAnimesPage()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        animeFromUrl(query)?.let { return AnimesPage(listOf(it), false) }
        val year = filters.firstInstanceOrNull<YearFilter>()?.value?.toIntOrNull()
        val genres = filters.firstInstanceOrNull<GenreFilter>()
        return catalog(
            page = page,
            sort = filters.firstInstanceOrNull<SortFilter>()?.toDto() ?: SortDto("POPULARITY", "DESC"),
            filter = CatalogFilterDto(
                query = query.trim().ifEmpty { null },
                statusIn = filters.firstInstanceOrNull<StatusFilter>()?.selected,
                seasonIn = filters.firstInstanceOrNull<SeasonFilter>()?.selected,
                seasonYearMin = year,
                seasonYearMax = year,
                formatIn = filters.firstInstanceOrNull<FormatFilter>()?.checked,
                genres = genres?.included,
                excludedGenres = genres?.excluded,
                subDubFilter = filters.firstInstanceOrNull<AudioFilter>()?.value,
            ),
        )
    }

    private suspend fun catalog(page: Int, sort: SortDto, filter: CatalogFilterDto = CatalogFilterDto()): AnimesPage {
        val variables = CatalogVariables(filter, listOf(sort), PAGE_SIZE, (page - 1) * PAGE_SIZE)
        return client.post("$graphqlUrl/graphql", graphQLBody(CATALOG_QUERY, variables = variables))
            .parseGraphQLAs<CatalogDto>()
            .catalogAnime
            .toAnimesPage()
    }

    /** A link to a title or one of its episodes, as opened from either mirror. */
    private suspend fun animeFromUrl(query: String): SAnime? {
        val url = query.trim().toHttpUrlOrNull() ?: return null
        if (url.host !in MIRROR_HOSTS) return null
        val slug = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: url.queryParameter("id")
        val variables = when (url.pathSegments.first()) {
            "info" -> slug?.let { AnimeVariables(anilistId = it.toIntOrNull(), id = it.takeIf { id -> id.toIntOrNull() == null }) }
            "anime" -> slug?.substringAfterLast('-')?.toIntOrNull()?.let { AnimeVariables(anilistId = it) }
            "watch" -> if (url.pathSegments.size > 1) {
                slug?.substringBeforeLast("-episode-")?.substringAfterLast('-')?.toIntOrNull()?.let { AnimeVariables(anilistId = it) }
            } else {
                slug?.let { AnimeVariables(id = it) }
            }
            else -> null
        } ?: throw Exception("Unsupported url")
        return anime(DETAILS_QUERY, variables).toSAnime().apply { initialized = true }
    }

    override fun getFilterList() = getFilters()

    // =============================== Details ==============================

    // "<id>|<AniList id>": the site's links and embeds take the second, its API the first
    override fun getAnimeUrl(anime: SAnime): String {
        val (id, anilistId) = anime.url.split('|')
        return if (isAnidap) "$baseUrl/info/$id" else "$baseUrl/anime/${id.substringBeforeLast('-')}-$anilistId"
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (id, anilistId, number) = episode.url.split('|')
        return if (isAnidap) {
            "$baseUrl/watch?id=$id&ep=$number"
        } else {
            "$baseUrl/watch/${id.substringBeforeLast('-')}-$anilistId-episode-$number"
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) anime(DETAILS_QUERY, anime.toVariables()).toSAnime(anime.url) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private fun SAnime.toVariables() = AnimeVariables(anilistId = url.substringAfter('|').toInt())

    private suspend fun anime(query: String, variables: AnimeVariables): AnimeDto = client.post("$graphqlUrl/graphql", graphQLBody(query, variables = variables))
        .parseGraphQLAs<AnimeResponse>()
        .anime ?: throw Exception("The site doesn't have this title")

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        // SimpleDateFormat isn't thread-safe, and updates can run concurrently
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return client.get("$restUrl/episodes?id=${anime.url.substringBefore('|')}")
            .parseAs<List<EpisodeDto>>()
            .filter { it.isAvailable }
            .map { it.toSEpisode(anime.url, dateFormat) }
            .sortedByDescending { it.episode_number }
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val dto = anime(RELATED_QUERY, anime.toVariables())
        return listOf(
            Related("Relations", dto.relations.toSAnimeList()),
            Related("Recommendations", dto.recommendations.toSAnimeList()),
        ).filter { it.animes.isNotEmpty() }
    }

    // =============================== Hosters ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (id, anilistId, number) = episode.url.split('|')
        // Koto and Zoro don't come from this API, so they are still offered when it fails
        val servers = try {
            client.get("$restUrl/servers?id=$id&epNum=$number").parseAs<ServersDto>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ServersDto()
        }
        val disabled = preferences.getStringSet(PREF_DISABLED_KEY, emptySet())!!
        val audios = mapOf(AUDIO_SUB to servers.subProviders, AUDIO_DUB to servers.dubProviders)
        return audios.flatMap { (audio, providers) ->
            if (providers.isEmpty() && audios.values.any { it.isNotEmpty() }) return@flatMap emptyList()
            val urls = providers.associate { it.id to "$restUrl/sources?id=$id&epNum=$number&type=$audio&providerId=${it.id}" } +
                (SERVER_KOTO to "https://megaplay.buzz/stream/ani/$anilistId/$number/$audio") +
                (SERVER_ZORO to "${VidcloudExtractor.ORIGIN}/s-1/$anilistId/$number/$audio")
            urls.filterKeys { it !in disabled }.map { (server, url) ->
                Hoster(
                    hosterUrl = url,
                    hosterName = "${SERVERS[server] ?: server.replaceFirstChar(Char::uppercase)} (${AUDIO_LABELS[audio]})",
                    internalData = "$server|$audio",
                )
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferredServer
        val audio = preferredAudio
        return sortedWith(
            compareByDescending<Hoster> { it.internalData.endsWith("|$audio") }
                .thenByDescending { it.internalData.startsWith("$server|") },
        )
    }

    private val preferredServer get() = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

    private val preferredAudio get() = preferences.getString(PREF_AUDIO_KEY, AUDIO_SUB)!!

    // =============================== Videos ===============================

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val megaPlayExtractor by lazy { MegaPlayExtractor(client) }
    private val vidcloudExtractor by lazy { VidcloudExtractor(client, headers, playlistUtils) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val (server, audio) = hoster.internalData.split('|')
        val videos = when (server) {
            SERVER_KOTO -> megaPlayExtractor.videosFromUrl(hoster.hosterUrl, headers, EMBED_REFERER)
            SERVER_ZORO -> vidcloudExtractor.videosFromUrl(hoster.hosterUrl, EMBED_REFERER, isDub = audio == AUDIO_DUB)
            else -> videosFromApi(hoster.hosterUrl, server)
        }
        // Without a preferred video the app waits for every server before it plays
        val isPreferred = server == preferredServer && audio == preferredAudio
        val language = AUDIO_LANGUAGES.getValue(audio)
        videos.sortVideos().mapIndexed { index, video ->
            video.copy(
                preferred = isPreferred && index == 0,
                // The app picks the track in the device's language, whatever the order
                audioTracks = video.audioTracks.filter { it.lang.startsWith(language) }.ifEmpty { video.audioTracks },
                // The segments are MPEG-TS with image and text extensions
                mpvArgs = listOf("demuxer-lavf-o" to "force_mpegts=1"),
                ffmpegStreamArgs = listOf("force_mpegts" to "1"),
            )
        }
    }

    private suspend fun videosFromApi(url: String, server: String): List<Video> {
        val dto = client.get(url, cacheControl = CacheControl.FORCE_NETWORK).parseAs<SourcesDto>()
        val videoHeaders = headers.newBuilder().apply {
            dto.headers?.referer?.let { set("Referer", it) }
            dto.headers?.origin?.let { set("Origin", it) }
            // The API gives another site's Referer, which most of the segment hosts refuse
            if (server == SERVER_SORA) {
                set("Referer", "$SORA_ORIGIN/")
                set("Origin", SORA_ORIGIN)
            }
        }.build()
        return dto.sources.flatMap { source ->
            // Fails on an error page, which PlaylistUtils would list as a video
            client.get(source.url, videoHeaders).close()
            playlistUtils.extractFromHls(
                source.url,
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                subtitleList = dto.subtitles,
            )
        }.map { it.copy(timestamps = dto.timestamps, internalData = dto.thumbnailsUrl.orEmpty()) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.startsWith("${quality}p") }
                .thenByDescending { it.videoTitle.substringBefore('p').toIntOrNull() ?: 0 },
        )
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val vttUrl = video.internalData.toHttpUrlOrNull() ?: return null
        return VideoThumbnails.fromVtt(client.get(vttUrl, video.headers ?: headers))
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVERS.values.toList(),
            entryValues = SERVERS.keys.toList(),
        )
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = AUDIO_SUB,
            title = "Preferred audio",
            summary = "%s",
            entries = AUDIO_LABELS.values.toList(),
            entryValues = AUDIO_LABELS.keys.toList(),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
        screen.addSetPreference(
            key = PREF_DISABLED_KEY,
            default = emptySet(),
            title = "Disabled servers",
            summary = "Servers that are left out of the list",
            entries = SERVERS.values.toList(),
            entryValues = SERVERS.keys.toList(),
        )
    }

    companion object {
        private const val ANIDAP_HOST = "anidap.lol"
        private val MIRROR_HOSTS = setOf("animex.one", ANIDAP_HOST)

        // The embeds are asked for as Animex's, whichever mirror is selected
        private const val EMBED_REFERER = "https://animex.one/"
        private const val SORA_ORIGIN = "https://krussdomi.com"

        private const val PAGE_SIZE = 30

        private const val AUDIO_SUB = "sub"
        private const val AUDIO_DUB = "dub"
        private val AUDIO_LABELS = mapOf(AUDIO_SUB to "Sub", AUDIO_DUB to "Dub")
        private val AUDIO_LANGUAGES = mapOf(AUDIO_SUB to "Japanese", AUDIO_DUB to "English")

        private const val SERVER_SORA = "sora"
        private const val SERVER_KOTO = "koto"
        private const val SERVER_ZORO = "zoro"
        private val SERVERS = mapOf(
            "nero" to "Nero",
            "yuki" to "Yuki",
            "zuna" to "Zuna",
            SERVER_SORA to "Sora",
            SERVER_KOTO to "Koto",
            SERVER_ZORO to "Zoro",
        )

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "yuki"
        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_DISABLED_KEY = "pref_disabled_servers"

        private val QUALITIES = listOf("1080", "720", "480", "360")
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
