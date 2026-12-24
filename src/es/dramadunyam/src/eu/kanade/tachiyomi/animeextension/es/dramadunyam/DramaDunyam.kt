package eu.kanade.tachiyomi.animeextension.es.dramadunyam

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.lib.i18n.Intl
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@Source
abstract class DramaDunyam : AniSource() {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val intl by lazy {
        Intl(
            language = Locale.getDefault().language,
            baseLanguage = "es",
            availableLanguages = setOf("es", "en"),
            classLoader = this::class.java.classLoader!!,
        )
    }

    // baseUrl carries the /es locale used by the public pages; the API lives at the site root.
    private val siteRoot get() = baseUrl.toHttpUrl().resolve("/")!!.toString().removeSuffix("/")

    private fun api(path: String) = "$siteRoot/api/$path".toHttpUrl().newBuilder().addQueryParameter("lang", "es")

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)
        .addInterceptor(::renewViewingTicket)
        .dns(::lookupIpv4)

    // The play endpoint can answer 403 over IPv6, and OkHttp tries those addresses first
    private fun lookupIpv4(hostname: String): List<InetAddress> {
        val addresses = network.client.dns.lookup(hostname)
        return addresses.filterIsInstance<Inet4Address>().ifEmpty { addresses }
    }

    // Most of the API answers 412 without the viewing ticket cookie, which the site's own scripts
    // obtain from /api/config and renew the same way once it expires.
    // The play endpoint uses its own ticket instead, see playback().
    private fun renewViewingTicket(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (response.code != 412 || request.url.encodedPath.startsWith(PLAY_PATH)) return response
        response.close()
        chain.proceed(GET(api("config").build(), headers)).close()
        val retried = chain.proceed(request)
        if (retried.code == 412) {
            retried.close()
            throw IOException(intl["browser_check_required"])
        }
        return retried
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = seriesPage(api("series").addQueryParameter("type", "populer"), page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = api("yeni-eklenenler")
            .addQueryParameter("sayfa", page.toString())
            .addQueryParameter("adet", PAGE_SIZE.toString())
            .build()
        val latest = client.get(url).parseAs<LatestPage>()
        return AnimesPage(latest.items.map { it.toSAnime(siteRoot) }, latest.hasNextPage)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val section = filters.firstInstance<SectionFilter>().value
        val platform = filters.firstInstance<PlatformFilter>().value
        val genre = filters.firstInstance<GenreFilter>().value

        if (section.startsWith(RANKING_PREFIX) && query.isBlank()) {
            val url = api("siralama").addQueryParameter("donem", section.removePrefix(RANKING_PREFIX)).build()
            return AnimesPage(client.get(url).parseAs<RankingPage>().items.map { it.toSAnime(siteRoot) }, hasNextPage = false)
        }

        val url = api("series").apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            if (!section.startsWith(RANKING_PREFIX)) addQueryParameter("type", section)
            if (platform.isNotEmpty()) addQueryParameter("platform", platform)
            if (genre.isNotEmpty()) addQueryParameter("tag", genre)
        }
        return seriesPage(url, page)
    }

    override fun getFilterList() = filterList(intl)

    private suspend fun seriesPage(url: HttpUrl.Builder, page: Int): AnimesPage {
        val series = client.get(
            url.addQueryParameter("page", page.toString()).addQueryParameter("limit", PAGE_SIZE.toString()).build(),
        ).parseAs<SeriesPage>()
        return AnimesPage(series.data.map { it.toSAnime(siteRoot) }, series.hasNextPage)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val series = seriesDetails(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) series.toSAnime(siteRoot) else anime,
            episodes = if (fetchEpisodes) episodeList(anime.url, series.availableEpisodes) else episodes,
        )
    }

    // Episodes are numbered from 1 and only their count is published.
    private fun episodeList(seriesUrl: String, count: Int) = (count downTo 1).map { number ->
        SEpisode.create().apply {
            url = "$seriesUrl/episodio-$number"
            name = intl.format("episode_name", number)
            episode_number = number.toFloat()
        }
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val similar = seriesDetails(anime.url).similar.map { it.toSAnime(siteRoot) }
        return listOf(Related(intl["related_similar"], similar))
    }

    private suspend fun seriesDetails(seriesUrl: String) = client.get(api("series/${seriesUrl.substringAfterLast('/')}").build()).parseAs<SeriesDto>()

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val seriesUrl = episode.url.substringBefore("/episodio-")
        val number = episode.url.substringAfterLast("-")
        val seriesId = seriesDetails(seriesUrl).id
        val referer = "$baseUrl/series/${seriesUrl.substringAfterLast('/')}/episode-$number"
        val playback = playback("$siteRoot$PLAY_PATH$seriesId/$number", referer)
        val streamUrl = playback.url ?: return emptyList()
        val video = Video(
            videoUrl = streamUrl,
            videoTitle = "Drama Dunyam",
            headers = streamHeaders,
            subtitleTracks = playback.subtitles.map { Track(resolveSiteUrl(it.src), it.language.uppercase()) },
        )
        return listOf(Hoster(hosterUrl = streamUrl, hosterName = "Drama Dunyam", videoList = listOf(video)))
    }

    // The site prepares some episodes on demand: it answers "bekle" (wait) with a delay until the link
    // is ready, and 412 when the play ticket cookie is missing or expired.
    private suspend fun playback(playUrl: String, referer: String): PlaybackDto {
        val playHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", referer)
            .build()
        val deadline = System.currentTimeMillis() + PLAY_WAIT_MILLIS
        var ticketRenewed = false
        while (true) {
            val response = playClient.get(playUrl, playHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            if (response.code == 412 && !ticketRenewed) {
                response.close()
                renewPlayTicket()
                ticketRenewed = true
                continue
            }
            if (!response.isSuccessful) {
                response.close()
                throw IOException(intl.format("play_link_unavailable", "HTTP ${response.code}"))
            }
            val playback = response.parseAs<PlaybackDto>()
            if (playback.isReady) return playback
            if (!playback.isPending || System.currentTimeMillis() >= deadline) {
                throw IOException(intl.format("play_link_unavailable", playback.status ?: "?"))
            }
            delay(playback.waitSeconds.coerceIn(1, 5).seconds)
        }
    }

    private suspend fun renewPlayTicket() = playTicketLock.withLock {
        val challenge = playClient.get("$siteRoot$TICKET_PATH", headers, CacheControl.FORCE_NETWORK).parseAs<TicketChallenge>()
        val nonce = withContext(Dispatchers.Default) { solvePlayTicket(challenge.seed, challenge.difficulty) }
        playClient.post("$siteRoot$TICKET_PATH", headers, TicketAnswer(challenge.seed, nonce.toString()).toJsonRequestBody()).close()
    }

    private val playClient by lazy { client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build() }

    private val playTicketLock = Mutex()

    private fun resolveSiteUrl(url: String) = if (url.startsWith("/")) siteRoot + url else url

    private val streamHeaders get() = headers.newBuilder()
        .set("Referer", "$siteRoot/")
        .set("Origin", siteRoot)
        .build()

    companion object {
        private const val PAGE_SIZE = 48
        private const val PLAY_PATH = "/api/play/"
        private const val TICKET_PATH = "/api/b"
        private const val PLAY_WAIT_MILLIS = 30_000L
    }
}
