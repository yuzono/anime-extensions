package eu.kanade.tachiyomi.animeextension.all.streamingcommunity

import android.util.Log
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.AgeFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.FeaturedFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.GenresFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.QualityFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.ScoreFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.ServiceFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.SortFilter
import eu.kanade.tachiyomi.animeextension.all.streamingcommunity.Filters.YearFilter
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.CustomUrlPreferences
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class StreamingCommunity :
    AniSource(),
    ConfigurableAnimeSource {

    private val showType
        get() = when {
            name.endsWith("(Movie)") -> "movie"
            name.endsWith("(Tv)") -> "tv"
            else -> error("No show type in source name: $name")
        }

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = followRedirects(false)
        .addInterceptor { chain ->
            val maxRedirects = 5
            var request = chain.request()
            var response = chain.proceed(request)
            var redirectCount = 0

            while (response.isRedirect && redirectCount < maxRedirects) {
                val newUrl = response.header("Location") ?: break
                val newUrlHttp = request.url.resolve(newUrl) ?: break
                // Only the site's own redirects move it, not those of the video and image hosts; a new
                // scheme or port counts too, so an http-to-https redirect is followed only once
                val newOrigin = newUrlHttp.resolve("/")?.toString()?.trimEnd('/')
                if (request.url.host == baseUrl.toHttpUrl().host && newOrigin != null && newOrigin != baseUrl) {
                    updateDomain(newOrigin)
                }
                response.close()
                request = request.newBuilder()
                    .url(newUrlHttp)
                    .apply {
                        apiHeaders["Origin"]?.let { header("Origin", it) }
                        apiHeaders["Referer"]?.let { header("Referer", it) }
                    }
                    .build()
                response = chain.proceed(request)
                redirectCount++
            }
            if (response.isRedirect && redirectCount >= maxRedirects) {
                response.close()
                throw java.io.IOException("Too many redirects: $maxRedirects")
            }
            response
        }

    private val subtitleInterceptor = SubtitleInterceptor()

    override val streamInterceptors: List<StreamInterceptor> = listOf(subtitleInterceptor)

    // The custom URL setting holds the site's origin; its pages live under the language
    private val siteUrl get() = "$baseUrl/$lang"

    override val supportsLatest = true

    private val intl = Intl(
        language = Locale(lang).language,
        baseLanguage = "en",
        availableLanguages = setOf("en", "it"),
        classLoader = this::class.java.classLoader!!,
    )

    private val apiHeaders: Headers
        get() = headers.newBuilder()
            .add("Origin", baseUrl)
            .add("Referer", "$baseUrl/")
            .build()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = when (page) {
            1 -> "$siteUrl/browse/top10?type=$showType"
            2 -> "$siteUrl/browse/trending?type=$showType"
            else -> "$siteUrl/archive?type=$showType&sort=views&page=${page - 2}"
        }
        return parseBrowsePage(client.get(url, apiHeaders))
    }

    // The CDN the latest listing named, with the domain it came from, so a domain change drops it
    private var listingCdn: Pair<String, String>? = null

    private val imageCdn: String
        get() = listingCdn?.takeIf { it.first == baseUrl }?.second
            ?: "https://cdn.${baseUrl.toHttpUrl().host}/images/"

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = parseBrowsePage(client.get("$siteUrl/browse/latest?type=$showType&page=$page", apiHeaders))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val genresFilter = filters.firstInstanceOrNull<GenresFilter>()
        val featuredFilter = filters.firstInstanceOrNull<FeaturedFilter>()
        val sortFilter = filters.firstInstanceOrNull<SortFilter>()
        val yearFilter = filters.firstInstanceOrNull<YearFilter>()
        val scoreFilter = filters.firstInstanceOrNull<ScoreFilter>()
        val serviceFilter = filters.firstInstanceOrNull<ServiceFilter>()
        val qualityFilter = filters.firstInstanceOrNull<QualityFilter>()
        val ageFilter = filters.firstInstanceOrNull<AgeFilter>()

        val httpUrlBuilder = siteUrl.toHttpUrl().newBuilder()
        httpUrlBuilder.apply {
            addPathSegment("archive")
            addQueryParameter("search", query)
            if (sortFilter?.isDefault() == false) {
                addQueryParameter(sortFilter.uri, sortFilter.toUriPart())
            }
            if (yearFilter?.isDefault() == false) {
                addQueryParameter(yearFilter.uri, yearFilter.toUriPart())
            }
            if (scoreFilter?.isDefault() == false) {
                addQueryParameter(scoreFilter.uri, scoreFilter.toUriPart())
            }
            if (serviceFilter?.isDefault() == false) {
                addQueryParameter(serviceFilter.uri, serviceFilter.toUriPart())
            }
            if (qualityFilter?.isDefault() == false) {
                addQueryParameter(qualityFilter.uri, qualityFilter.toUriPart())
            }
            if (ageFilter?.isDefault() == false) {
                addQueryParameter(ageFilter.uri, ageFilter.toUriPart())
            }
        }

        genresFilter?.addToUri(httpUrlBuilder)

        if (featuredFilter?.isDefault() == false) {
            httpUrlBuilder.addQueryParameter(featuredFilter.uri, featuredFilter.toUriPart())
        }

        httpUrlBuilder.apply {
            addQueryParameter("type", showType)
            addQueryParameter("page", page.toString())
        }

        return parseBrowsePage(client.get(httpUrlBuilder.build(), apiHeaders))
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$siteUrl/titles/${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val response = client.get(getAnimeUrl(anime))
        val showUrl = response.request.url
        val data = response.getData().parseAs<SingleShowResponse>().props

        return SAnimeUpdate(
            anime = if (fetchDetails) {
                val title = data.title ?: error("Anime details parsing error: title is null.")
                title.toSAnimeUpdate(intl).apply {
                    url = anime.url
                    this.title = title.name
                    thumbnail_url = anime.thumbnail_url
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeList(data, showUrl) else episodes,
        )
    }

    override val hasRelatedAnime = true

    override val relatedAnimeBySearch = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val sliders = client.get(getAnimeUrl(anime)).getData().parseAs<SingleShowResponse>().props.sliders

        return sliders.orEmpty().map { slider -> Related(slider.label, slider.titles.map { it.toSAnime(imageCdn) }) }
    }

    // ============================== Episodes ==============================

    override fun getEpisodeUrl(episode: SEpisode): String = if (episode.url.startsWith("https://")) episode.url else "$siteUrl/watch/${episode.url}"

    private suspend fun episodeList(data: SingleShowResponse.SingleShowObject, showUrl: HttpUrl): List<SEpisode> {
        val episodeList = mutableListOf<SEpisode>()

        if (data.title == null) return emptyList()

        if (data.loadedSeason == null) {
            episodeList.add(
                SEpisode.create().apply {
                    name = "Film"
                    url = data.title.id.toString()
                    date_upload = with(data.title) {
                        (release_date ?: last_air_date)?.let(::parseDate)
                            ?: (created_at ?: updated_at)?.let(::parseDateTime)
                            ?: 0L
                    }
                },
            )
        } else {
            val seasonIntl = intl["season"]
            val episodeIntl = intl["episode"]

            // Concurrently fetch episode data for all seasons
            val allSeasonEpisodes = coroutineScope {
                data.title.seasons.map { season ->
                    async {
                        val episodes = if (season.id == data.loadedSeason.id) {
                            data.loadedSeason.episodes
                        } else {
                            client.get("$showUrl/season-${season.number}", apiHeaders)
                                .getData()
                                .parseAs<SingleShowResponse>()
                                .props.loadedSeason?.episodes
                                ?: emptyList()
                        }
                        Pair(season, episodes)
                    }
                }.awaitAll()
            }

            allSeasonEpisodes.forEach { (season, episodeData) ->
                episodeData.forEach { episode ->
                    episodeList.add(
                        SEpisode.create().apply {
                            name = "$seasonIntl ${season.number} $episodeIntl ${episode.number} - ${episode.name}"
                            url = "${data.title.id}?episode_id=${episode.id}&next_episode=1"
                            date_upload = season.release_date?.let(::parseDate)
                                ?: (episode.created_at ?: episode.updated_at)?.let(::parseDateTime)
                                ?: 0L
                        },
                    )
                }
            }
        }

        val episodes = episodeList
            .mapIndexed { index, episode ->
                episode.apply {
                    episode_number = (index + 1).toFloat()
                }
            }
            .reversed()

        return data.title.preview?.let {
            episodes +
                SEpisode.create().apply {
                    name = "Preview"
                    episode_number = 0F
                    url = it.embed_url
                }
        } ?: episodes
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = episode.url
        val iframeUrl = if (url.startsWith("https://")) {
            url
        } else {
            client.get("$siteUrl/iframe/$url").use {
                it.asJsoup()
                    .selectFirst("iframe[src]")?.attr("abs:src")
                    ?: error("Failed to extract iframe")
            }
        }
        return vixCloudHosters(iframeUrl)
    }

    // https://vixcloud.co/embed/262817?token=321fd9c4f94fcd28b522d1f3ba2a8d77&expires=1752778149&canPlayFHD=1&canBypassAds=1
    private suspend fun vixCloudHosters(iframeUrl: String): List<Hoster> {
        val iframeHeaders = headers.newBuilder()
            .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .add("Host", iframeUrl.toHttpUrl().host)
            .add("Referer", "$siteUrl/")
            .build()

        val iframe = client.get(iframeUrl, iframeHeaders).asJsoup()
        val script = iframe.selectFirst("script:containsData(masterPlaylist)")?.data()
            ?: error("Failed to extract masterPlaylist script")
        val playlistUrl = PLAYLIST_URL_REGEX.find(script)?.groupValues?.get(1)
            ?: error("Failed to extract playlist URL")
        val token = TOKEN_REGEX.find(script)?.groupValues?.get(1)
            ?: error("Failed to extract token")
        val expires = EXPIRES_REGEX.find(script)?.groupValues?.get(1)
            ?: error("Failed to extract expires")

        // `h=1` asks vixcloud for the FHD rendition set. It now answers 403
        // whenever the embed says the session may not play FHD, which was every
        // title sampled - so only send it when the player itself would.
        val canPlayFhd = CAN_PLAY_FHD_REGEX.find(script)?.groupValues?.get(1) == "true"

        // The player lists its mirror servers in `window.streams`, the active one
        // first; each becomes a hoster. Every mirror's master playlist carries the
        // same renditions and subtitle/audio lists. Fall back to the plain master
        // playlist when the array is missing or unparsable.
        val servers = STREAMS_REGEX.find(script)?.groupValues?.get(1)
            ?.let { streams ->
                runCatching { streams.parseAs<List<StreamServer>>() }
                    .onFailure { Log.w(TAG, "Could not parse window.streams: $it") }
                    .getOrNull()
            }
            .orEmpty()
            .sortedByDescending(StreamServer::isActive)

        val masterPlUrl = buildMasterPlaylistUrl(playlistUrl, token, expires, canPlayFhd)

        // A failing mirror falls back to the plain master playlist. Only the first
        // hoster warms its subtitles up: the mirrors list the same tracks, under
        // urls that differ only in the mirror parameter.
        return servers.mapIndexed { index, server ->
            val serverPlaylistUrl = buildMasterPlaylistUrl(server.url, token, expires, canPlayFhd)
            Hoster(
                hosterUrl = serverPlaylistUrl,
                hosterName = server.name ?: "Server ${index + 1}",
                internalData = HosterData(serverPlaylistUrl, masterPlUrl, warmUp = index == 0).toJsonString(),
            )
        }.ifEmpty {
            listOf(Hoster(hosterUrl = masterPlUrl, hosterName = "VixCloud", internalData = HosterData(masterPlUrl, null, warmUp = true).toJsonString()))
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val videos = withContext(Dispatchers.IO) {
            val mirrorVideos = try {
                playlistUtils.extractFromHls(playlistUrl = data.playlistUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The url carries a signed token: keep it out of the log
                Log.w(TAG, "Mirror ${hoster.hosterName} failed: $e")
                emptyList()
            }
            mirrorVideos.ifEmpty {
                ensureActive()
                data.fallbackUrl?.takeIf { it != data.playlistUrl }
                    ?.let { playlistUtils.extractFromHls(playlistUrl = it) }
                    .orEmpty()
            }
        }
        return videos.dedupeTracks(data.warmUp)
    }

    /**
     * Subtitle tracks are served through [SubtitleInterceptor] - see that class
     * for why the upstream rendition URLs are slow to open - and warmed up here.
     * Audio tracks keep their upstream URLs, since the player streams those as
     * the HLS renditions they already are. Both are deduplicated: a playlist that
     * advertises the same rendition twice would otherwise list each language twice.
     */
    private fun List<Video>.dedupeTracks(warmUp: Boolean): List<Video> {
        // Every argument instead of copy(): both apps have exactly these constructors
        val videos = map { video ->
            Video(
                videoUrl = video.videoUrl,
                videoTitle = video.videoTitle,
                resolution = video.resolution,
                bitrate = video.bitrate,
                headers = video.headers ?: headers,
                preferred = video.preferred,
                subtitleTracks = video.subtitleTracks.distinctBy(Track::url),
                audioTracks = video.audioTracks.distinctBy(Track::url),
                timestamps = video.timestamps,
                mpvArgs = video.mpvArgs,
                ffmpegStreamArgs = video.ffmpegStreamArgs,
                ffmpegVideoArgs = video.ffmpegVideoArgs,
                internalData = video.internalData,
                initialized = video.initialized,
            )
        }
        if (warmUp) {
            videos.firstOrNull()?.let { subtitleInterceptor.warmUp(client, it.subtitleTracks, it.headers ?: headers) }
        }
        return videos
    }

    private fun buildMasterPlaylistUrl(base: String, token: String, expires: String, canPlayFhd: Boolean) = base + (if ('?' in base) '&' else '?') + (if (canPlayFhd) "h=1&" else "") + "token=$token&expires=$expires&lang=$lang"

    // ============================= Utilities ==============================

    private fun parseBrowsePage(response: Response): AnimesPage {
        val animeList = parseBrowse(response)
        return AnimesPage(animeList, browseHasNextPage(response, animeList.size))
    }

    private fun parseBrowse(response: Response): List<SAnime> = response.getData().parseAs<BrowseResponse>().props.also { props ->
        props.cdn_url?.takeIf { it.isNotBlank() }?.let { listingCdn = baseUrl to "$it/images/" }
    }.titles.map { it.toSAnime(imageCdn) }

    private fun browseHasNextPage(response: Response, size: Int): Boolean {
        val url = response.request.url
        return when {
            // Popular hands out top10, then trending, then the archive. These two
            // are fixed-size slices - top10 always answers with exactly 10 - so a
            // short result never means the end; the *next* page is another
            // endpoint entirely. Checked before the size test for that reason.
            url.encodedPath.contains(TOP10_TRENDING_REGEX) -> true
            size < PAGE_SIZE -> false
            // The site serves at most MAX_ARCHIVE_PAGES archive pages and answers 503 beyond that.
            url.encodedPath.endsWith("/archive") -> (url.queryParameter("page")?.toIntOrNull() ?: 1) < MAX_ARCHIVE_PAGES
            else -> true
        }
    }

    private fun Response.getData(): String = if (headers["content-type"]?.contains("application/json") == true) {
        body.string()
    } else {
        asJsoup().selectFirst("div#app[data-page]")
            ?.attr("data-page")
            ?.replace("&quot;", "\"")
            ?: error("Failed to extract data-page")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy(
                { it.videoTitle.contains("${quality}p") },
                { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    companion object {
        private const val TAG = "StreamingCommunity"
        private const val PAGE_SIZE = 60
        private const val MAX_ARCHIVE_PAGES = 20

        private val TOP10_TRENDING_REGEX = Regex("""/browse/(top10|trending)""")
        private val PLAYLIST_URL_REGEX = Regex("""url: ?'(.*?)'""")
        private val EXPIRES_REGEX = Regex("""'expires': ?'(\d+)'""")
        private val TOKEN_REGEX = Regex("""'token': ?'([\w-]+)'""")

        // window.streams = [{"name":"Server1","active":false,"url":"...playlist/594985?b=1\\u0026ub=1"},
        //                   {"name":"Server2","active":1,"url":"...playlist/594985?b=1\\u0026ab=1"}]
        private val STREAMS_REGEX = Regex("""window\.streams\s*=\s*(\[.*?\}\s*\])""", RegexOption.DOT_MATCHES_ALL)
        private val CAN_PLAY_FHD_REGEX = Regex("""window\.canPlayFHD\s*=\s*(\w+)""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = listOf("1080", "720", "480", "360")
        private val PREF_QUALITY_DEFAULT = PREF_QUALITY_VALUES.first()

        // The API sends microseconds ("2023-08-21T19:51:07.000000Z"): parse up to the seconds
        private val DATE_TIME_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        }

        internal fun parseStatus(statusString: String?): Int = when (statusString) {
            "Ended" -> SAnime.COMPLETED
            "Released" -> SAnime.COMPLETED
            "Returning Series" -> SAnime.ONGOING
            "Canceled" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }

        private fun parseDateTime(dateStr: String): Long = DATE_TIME_FORMATTER.tryParse(dateStr)

        private fun parseDate(dateStr: String): Long = DATE_FORMATTER.tryParse(dateStr)
    }

    // ============================== Settings ==============================

    private fun updateDomain(domain: String) {
        Log.i(TAG, "Updating domain to: $domain")
        preferences.edit().putString(CustomUrlPreferences.PREF_BASE_URL_KEY, domain).apply()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_VALUES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenresFilter(intl),
        SortFilter(intl),
        ScoreFilter(intl),
        YearFilter(intl),
        ServiceFilter(intl),
        QualityFilter(intl),
        AgeFilter(intl),
        AnimeFilter.Separator(),
        FeaturedFilter(intl),
    )
}
