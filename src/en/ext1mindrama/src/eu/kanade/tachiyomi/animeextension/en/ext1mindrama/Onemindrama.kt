package eu.kanade.tachiyomi.animeextension.en.ext1mindrama

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.en.ext1mindrama.extractors.AbyssExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Onemindrama :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val apiUrl get() = "https://api.${baseUrl.toHttpUrl().host}/api"

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 5, period = 1.seconds)

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }

    // The proxy CDN answers players with a Cloudflare challenge, which only the app's client can pass
    override val streamInterceptors = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = url.host == PROXY_CDN_HOST

            override fun intercept(chain: Interceptor.Chain) = chain.proceed(chain.request())
        },
    )

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getMovies(page, "views")

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getMovies(page, "latest_episode_updated_at")

    // ============================== Search ================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        query.trim().toHttpUrlOrNull()?.let { url ->
            if (url.host == baseUrl.toHttpUrl().host) return searchByUrl(url)
        }

        val sort = filters.firstInstanceOrNull<Filters.SortFilter>()?.toUriPart() ?: "views"
        val genre = filters.firstInstanceOrNull<Filters.GenreFilter>()?.toUriPart().orEmpty()
        return getMovies(page, sort) {
            if (query.isNotBlank()) addQueryParameter("search", query.trim())
            if (genre.isNotEmpty()) addQueryParameter("tag_ids", genre)
        }
    }

    private suspend fun searchByUrl(url: HttpUrl): AnimesPage {
        val segments = url.pathSegments
        val id = segments.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: throw Exception("Unsupported url")
        val movieId = when (segments.first()) {
            "movie-detail" -> id
            // The site links both /watching/<episodeId> and /watching/<movieId>?ep=N
            "watching" -> if (url.queryParameter("ep") != null) id else getEpisodeMovieId(id) ?: id
            else -> throw Exception("Unsupported url")
        }
        return AnimesPage(listOf(getMovie(movieId).toSAnime(videoDomain())), false)
    }

    private suspend fun getEpisodeMovieId(episodeId: String): String? = client.get("$apiUrl/episodes/$episodeId", ensureSuccess = false).use {
        if (it.isSuccessful) it.parseAs<DataDto<EpisodeDto>>().data.movieId else null
    }

    override fun getFilterList() = AnimeFilterList(
        Filters.SortFilter(),
        Filters.GenreFilter(),
    )

    private suspend fun getMovies(
        page: Int,
        sort: String,
        block: HttpUrl.Builder.() -> Unit = {},
    ): AnimesPage {
        val url = "$apiUrl/movies".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("sort", sort)
            .addQueryParameter("lang", lang)
            // About half of the catalogue has no episode yet
            .addQueryParameter("has_episodes", "true")
            .addQueryParameter("min_episodes", "1")
            .apply(block)
            .build()
        val dto = client.get(url).parseAs<DataDto<List<MovieDto>>>()
        val domain = videoDomain()
        return AnimesPage(dto.data.map { it.toSAnime(domain) }, dto.pagination?.hasNextPage == true)
    }

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val movieId = anime.url.substringAfterLast("/")
        return SAnimeUpdate(
            anime = if (fetchDetails) getMovie(movieId).toSAnime(videoDomain()) else anime,
            episodes = if (fetchEpisodes) getEpisodes(movieId) else episodes,
        )
    }

    private suspend fun getMovie(movieId: String): MovieDto = client.get("$apiUrl/movies/$movieId", cacheControl = CacheControl.FORCE_NETWORK)
        .parseAs<DataDto<MovieDto>>().data

    private fun MovieDto.toSAnime(domain: String) = SAnime.create().apply {
        url = "/movie-detail/$id"
        title = this@toSAnime.title.trim()
        thumbnail_url = imageUrl(domain, poster ?: backdrop)
        background_url = imageUrl(domain, backdrop)
        genre = category?.joinToString()
        author = director?.takeIf { it.isNotBlank() }
        status = when (this@toSAnime.status?.lowercase()) {
            "completed", "finished" -> SAnime.COMPLETED
            "ongoing", "airing" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            this@toSAnime.description?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it).append("\n\n") }
            originalTitle?.takeIf { it.isNotBlank() && it != title }?.let { append("Original title: ").append(it).append('\n') }
            country?.takeIf { it.isNotBlank() }?.let { append("Country: ").append(it).append('\n') }
            year?.let { append("Year: ").append(it).append('\n') }
            totalEpisodes?.let { append("Episodes: ").append(it).append('\n') }
        }.trim().takeIf { it.isNotEmpty() }
    }

    // ============================== Episodes ==============================

    private suspend fun getEpisodes(movieId: String): List<SEpisode> {
        val episodes = mutableListOf<EpisodeDto>()
        var page = 1
        do {
            val url = "$apiUrl/episodes".toHttpUrl().newBuilder()
                .addQueryParameter("movieId", movieId)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("limit", EPISODE_PAGE_SIZE.toString())
                .build()
            val dto = client.get(url, cacheControl = CacheControl.FORCE_NETWORK).parseAs<DataDto<List<EpisodeDto>>>()
            episodes += dto.data
            page++
        } while (dto.pagination?.hasNextPage == true && dto.data.isNotEmpty())

        val multiSeason = episodes.any { (it.seasonNumber ?: 1) > 1 }
        // Later seasons restart at 1: number them after the episodes of the seasons before
        var offset = 0
        val seasonOffsets = episodes.groupBy { it.seasonNumber ?: 1 }.toSortedMap().mapValues { (_, seasonEpisodes) ->
            offset.also { offset += seasonEpisodes.maxOf { it.episodeNumber ?: 0 } }
        }
        return episodes
            .distinctBy { it.id }
            .sortedWith(compareByDescending<EpisodeDto> { it.seasonNumber ?: 1 }.thenByDescending { it.episodeNumber ?: 0 })
            .map { it.toSEpisode(multiSeason, seasonOffsets[it.seasonNumber ?: 1] ?: 0) }
    }

    private fun EpisodeDto.toSEpisode(multiSeason: Boolean, offset: Int) = SEpisode.create().apply {
        url = "/watching/$id"
        val episodeName = title?.takeIf { it.isNotBlank() } ?: episodeNumber?.let { "EP $it" } ?: "Episode"
        name = if (multiSeason) "S${seasonNumber ?: 1} $episodeName" else episodeName
        episode_number = episodeNumber?.let { (offset + it).toFloat() } ?: -1f
        date_upload = dateFormat.tryParse(updatedAt)
    }

    // ============================ Hosters & Videos ========================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeId = episode.url.substringAfterLast("/")
        val servers = client.get("$apiUrl/episodes/$episodeId", cacheControl = CacheControl.FORCE_NETWORK)
            .parseAs<DataDto<EpisodeDto>>().data.servers.orEmpty()
            .filter { it.status.equals("active", ignoreCase = true) && (it.langCode == null || it.langCode == lang) }
            .sortedBy { it.priority ?: Int.MAX_VALUE }
        if (servers.isEmpty()) return emptyList()

        val videoDomain = videoDomain()
        return servers.mapNotNull { server ->
            val rawUrl = server.fullUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val url = if (rawUrl.startsWith("/")) "$videoDomain$rawUrl" else rawUrl
            val httpUrl = url.toHttpUrlOrNull() ?: return@mapNotNull null
            val name = server.serverName?.replace('_', ' ')?.takeIf { it.isNotBlank() } ?: httpUrl.host
            when {
                AbyssExtractor.isAbyssHost(httpUrl.host) -> Hoster(hosterUrl = url, hosterName = "$name (Abyss)")
                server.type.isDirect() || rawUrl.startsWith("/") || httpUrl.pathSegments.firstOrNull() == "stream" -> Hoster(
                    hosterUrl = url,
                    hosterName = name,
                    videoList = listOf(Video(videoUrl = url, videoTitle = name, headers = headers)),
                )
                else -> null
            }
        }
    }

    private fun String?.isDirect() = this?.contains("direct", ignoreCase = true) == true

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host ?: return emptyList()
        if (!AbyssExtractor.isAbyssHost(host)) return hoster.videoList.orEmpty()
        return abyssExtractor.videosFromUrl(hoster.hosterUrl).sortVideos()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains("${quality}p") }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality (Abyss)",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    // ============================== Utilities =============================

    @Volatile
    private var cachedVideoDomain: String? = null

    // The site serves its files from a domain it publishes in its settings
    private suspend fun videoDomain(): String {
        cachedVideoDomain?.let { return it }
        val domain = try {
            client.get("$apiUrl/settings/domains").parseAs<DataDto<DomainsDto>>().data.videoDomain?.let(::normalizeDomain)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return domain?.also { cachedVideoDomain = it } ?: DEFAULT_VIDEO_DOMAIN
    }

    private fun normalizeDomain(domain: String): String? {
        val trimmed = domain.trim().trimEnd('/').takeIf { it.isNotEmpty() } ?: return null
        val url = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        return url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
    }

    // The site loads images from its cover domain, which answers 403 to non-browser clients:
    // the video domain serves the same files
    private fun imageUrl(domain: String, path: String?): String? {
        val trimmed = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("/")) return "$domain$trimmed"
        val url = trimmed.toHttpUrlOrNull() ?: return null
        return if (url.encodedPath.startsWith("/uploads/")) "$domain${url.encodedPath}" else trimmed
    }

    companion object {
        private const val PAGE_SIZE = 20
        private const val EPISODE_PAGE_SIZE = 500
        private const val DEFAULT_VIDEO_DOMAIN = "https://img.1mindrama.net"
        private const val PROXY_CDN_HOST = "cdn-2.poke-black-and-white.net"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}
