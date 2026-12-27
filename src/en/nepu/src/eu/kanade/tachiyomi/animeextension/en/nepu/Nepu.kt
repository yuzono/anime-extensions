package eu.kanade.tachiyomi.animeextension.en.nepu

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.bodyString
import keiyoushi.utils.decodeHexToString
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Nepu : AniSource() {

    override val supportsLatest = true

    // The playlist and the subtitles sit behind the site's Cloudflare check, which only OkHttp
    // passes. The segment links only work from the IP address that got the playlist, and the
    // player may pick IPv4 where OkHttp used IPv6, so OkHttp loads those too.
    override val streamInterceptors = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = when (url.host) {
                baseUrl.toHttpUrl().host -> url.encodedPath == PLAYLIST_PATH || url.encodedPath.startsWith(SUBTITLES_PATH)
                else -> url.host.endsWith(SEGMENTS_HOST)
            }

            override fun intercept(chain: Interceptor.Chain) = chain.proceed(chain.request())
        },
    )

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getDiscovery(page, DiscoveryFilter(SORT_POPULAR))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getDiscovery(page, DiscoveryFilter(SORT_NEWEST))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        siteUrlEntry(query)?.let { return AnimesPage(listOf(it), false) }

        // The site answers 404 to an escaped slash
        val text = query.replace('/', ' ').trim()
        if (text.isEmpty()) return getDiscovery(page, filters.toDiscoveryFilter())

        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addPathSegment(text)
            .build()
        return client.get(url).asJsoup().toAnimesPage()
    }

    override fun getFilterList(): AnimeFilterList = nepuFilters()

    private suspend fun getDiscovery(page: Int, filter: DiscoveryFilter): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("discovery")
            .addQueryParameter("filter", filter.toJsonString())
            .addQueryParameter("page", page.toString())
            .build()
        return client.get(url).asJsoup().toAnimesPage()
    }

    // Audiobooks (/ebook/) are listed among the videos
    private fun Document.toAnimesPage() = AnimesPage(
        animes = select(".list-movie")
            .filter { it.selectFirst("a.list-title[href*=/movie/], a.list-title[href*=/show/]") != null }
            .map { it.toSAnime() },
        hasNextPage = selectFirst("ul.pagination a.page-link:contains(Next)") != null,
    )

    private fun Element.toSAnime() = SAnime.create().apply {
        val link = selectFirst("a.list-title")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.text()
        // Lazy-loaded in the listings, an inline style in the search results
        thumbnail_url = selectFirst(".media-cover")?.let { cover ->
            cover.absUrl("data-src").ifEmpty { COVER_REGEX.find(cover.attr("style"))?.groupValues?.get(1) }
        }
    }

    // Links to title and episode pages, opened from a browser or pasted into the search
    private suspend fun siteUrlEntry(query: String): SAnime? {
        val url = query.trim().toHttpUrlOrNull() ?: return null
        if (url.host != baseUrl.toHttpUrl().host && url.host != DEFAULT_HOST) return null
        val type = url.pathSegments[0].takeIf { it == "movie" || it == "show" }
        val slug = url.pathSegments.getOrNull(1)?.let(::cleanSlug)
        if (type == null || slug.isNullOrEmpty()) throw Exception("Unsupported url")

        val anime = SAnime.create().apply { this.url = "/$type/$slug" }
        return fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false)
            .anime.apply { initialized = true }
    }

    // In a browser the address bar shows "<visitor>-<session>-<slug>", where the slug may also be
    // hex of "<expiry>|<slug>/<rest of the path>". The plain slug opens the same page.
    private fun cleanSlug(segment: String): String {
        val slug = VISITOR_PREFIX_REGEX.replace(segment, "")
        if (slug == segment || !HEX_REGEX.matches(slug)) return slug
        return slug.decodeHexToString().substringAfter('|').substringBefore('/')
    }

    // ====================== Anime Details & Episodes ======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val isMovie = anime.url.startsWith("/movie/")
        if (!fetchDetails && isMovie) return SAnimeUpdate(anime, movieEpisode(anime))

        val document = client.get(baseUrl + anime.url).asJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toDetails(anime, isMovie) else anime,
            episodes = when {
                !fetchEpisodes -> episodes
                isMovie -> movieEpisode(anime)
                else -> document.toEpisodes()
            },
        )
    }

    private fun Document.toDetails(anime: SAnime, isMovie: Boolean) = SAnime.create().apply {
        url = anime.url
        title = selectFirst("h1")!!.text()
        thumbnail_url = selectFirst(".media-cover[data-src]")?.absUrl("data-src") ?: anime.thumbnail_url
        genre = detailOf("Genre")?.select("a")?.joinToString { it.text() }
        status = if (isMovie) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildString {
            detailOf("Overview")?.text()?.let { append(it, "\n\n") }
            detailOf("IMDB")?.text()?.let { append("IMDb: ", it, '\n') }
            detailOf("Release Date")?.text()?.let { append("Released: ", it, '\n') }
            select(".video-attr a[href*=/actor/]").joinToString { it.text() }
                .let { if (it.isNotEmpty()) append("Cast: ", it, '\n') }
        }.trim()
    }

    // A show has some labels in one row and their text in the next
    private fun Document.detailOf(label: String): Element? {
        val row = select(".video-attr").firstOrNull { it.selectFirst(".attr")?.text()?.startsWith(label) == true }
        return row?.selectFirst(".text") ?: row?.nextElementSibling()?.selectFirst(".text")
    }

    private fun movieEpisode(anime: SAnime) = listOf(
        SEpisode.create().apply {
            url = anime.url
            name = "Movie"
            episode_number = 1F
        },
    )

    private fun Document.toEpisodes(): List<SEpisode> {
        // Season 0 holds the specials: number them after the regular episodes
        val seasons = select(".tab-pane[id^=season-]")
            .map { it.id().removePrefix("season-") to it.select("a[href*=/episode/]") }
            .filter { it.second.isNotEmpty() }
            .sortedBy { it.first == "0" }
        val multiSeason = seasons.size > 1

        return seasons.flatMap { (season, links) -> links.map { season to it } }
            .mapIndexed { index, (season, link) ->
                val url = link.absUrl("href")
                val number = url.substringAfter("/episode/").substringBefore('/')
                val label = "Episode $number"
                val episodeTitle = link.selectFirst(".name")?.text()?.takeIf { it.isNotEmpty() && it != label }
                SEpisode.create().apply {
                    setUrlWithoutDomain(url)
                    name = listOfNotNull(if (multiSeason) "S${season}E$number" else label, episodeTitle).joinToString(": ")
                    episode_number = number.toFloatOrNull().takeIf { !multiSeason } ?: (index + 1).toFloat()
                }
            }
            .reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url).asJsoup()
        val panel = document.selectFirst("#nepuSubtitlePanel")
        return document.select(".btn-service[data-embed]").distinctBy { it.attr("data-embed") }.map { button ->
            Hoster(
                hosterName = button.selectFirst(".source-selected, .name")?.text() ?: name,
                internalData = EmbedData(
                    path = episode.url,
                    embedId = button.attr("data-embed"),
                    contentId = panel?.attr("data-content-id").orEmpty(),
                    episodeId = panel?.attr("data-episode-id").orEmpty(),
                ).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<EmbedData>()
        val pageHeaders = headers.newBuilder()
            .set("Referer", baseUrl + data.path)
            .build()
        val ajaxHeaders = pageHeaders.newBuilder()
            .set("Origin", baseUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()

        val body = FormBody.Builder().add("id", data.embedId).build()
        val embed = client.post("$baseUrl/ajax/embed", ajaxHeaders, body).bodyString()
        val playlist = PLAYLIST_REGEX.find(embed)?.groupValues?.get(1)?.parseAs<String>()
            ?: throw Exception("Playlist not found")

        return listOf(
            Video(
                videoUrl = baseUrl.toHttpUrl().resolve(playlist).toString(),
                videoTitle = hoster.hosterName,
                headers = pageHeaders,
                subtitleTracks = fetchSubtitles(data, ajaxHeaders),
            ),
        )
    }

    private suspend fun fetchSubtitles(data: EmbedData, ajaxHeaders: Headers): List<Track> = try {
        val body = FormBody.Builder()
            .add("content_id", data.contentId)
            .add("episode_id", data.episodeId)
            .add("video_id", data.embedId)
            .build()
        client.post("$baseUrl/ajax/subtitlecached", ajaxHeaders, body)
            .parseAs<SubtitlesDto>()
            .toTracks(baseUrl.toHttpUrl())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    companion object {
        // The app opens this host's links here whatever base URL is set; mirrors have the same paths
        private const val DEFAULT_HOST = "nepu.io"

        private const val PLAYLIST_PATH = "/ajax/hls"
        private const val SUBTITLES_PATH = "/storage/subtitles/"
        private const val SEGMENTS_HOST = ".maho-cdn.com"

        private val COVER_REGEX = Regex("""url\(['"]?([^'")]+)""")
        private val PLAYLIST_REGEX = Regex("""relayManifestUrl\s*=\s*("[^"]+")""")
        private val VISITOR_PREFIX_REGEX = Regex("""^[A-Za-z0-9_-]{4,64}-[a-f0-9]{32}-""")
        private val HEX_REGEX = Regex("""(?:[0-9a-fA-F]{2})+""")
    }
}
