package eu.kanade.tachiyomi.animeextension.es.samatodenvideos

import android.util.Base64
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

// Several of the video and image hosts refuse the blog's Referer but accept requests without one,
// so the default headers are kept as they are.
@Source
abstract class SamatoDenVideos : AniSource() {

    // Posts are only listed by date
    override val supportsLatest = false

    // For the covers
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(request.newBuilder().headers(request.headers.forHost(request.url.host)).build())
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchPosts(page, "$baseUrl/feeds/posts/default/-/$VIDEOS_LABEL".toHttpUrl())

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val labels = filters.firstInstanceOrNull<LabelFilter>()?.toQuery().orEmpty()
        val terms = "$labels ${query.trim()}".trim()
        if (terms.isEmpty()) return getPopularAnime(page)

        // Blogger ignores the label in the path when there is a query
        val url = "$baseUrl/feeds/posts/default".toHttpUrl().newBuilder()
            .addQueryParameter("q", "label:$VIDEOS_LABEL $terms")
            .build()
        return fetchPosts(page, url)
    }

    override fun getFilterList() = AnimeFilterList(LabelFilter())

    private suspend fun fetchPosts(page: Int, feedUrl: HttpUrl): AnimesPage {
        val url = feedUrl.newBuilder()
            .addQueryParameter("alt", "json")
            .addQueryParameter("max-results", PAGE_SIZE.toString())
            .addQueryParameter("start-index", ((page - 1) * PAGE_SIZE + 1).toString())
            .build()
        val posts = client.get(url).parseAs<FeedDto>().posts
        // Search feeds have neither a real total nor a link to the next page
        return AnimesPage(posts.map(PostDto::toSAnime), posts.size == PAGE_SIZE)
    }

    private suspend fun fetchPost(url: String): PostDto = client.get(url).parseAs<PostResponseDto>().entry

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val post = fetchPost(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) post.toSAnime().apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) post.toSEpisodes() else episodes,
        )
    }

    // The url is the post's feed, which doesn't tell the address of its page
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/search".toHttpUrl().newBuilder()
        .addQueryParameter("q", "\"${anime.title.replace("\"", "")}\"")
        .build()
        .toString()

    override fun getEpisodeUrl(episode: SEpisode): String = episode.legacyDto()?.referer ?: (baseUrl + episode.url.substringBefore("?"))

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val item = episode.legacyDto()?.toPlayerItem() ?: run {
            val url = (baseUrl + episode.url).toHttpUrl()
            val post = fetchPost("$baseUrl/feeds/posts/default/${url.queryParameter(POST_PARAM)}?alt=json")
            post.playerItems.getOrNull(url.fragment!!.toInt())
        } ?: return emptyList()

        val subtitles = item.subtitles.toJsonString()
        return item.playerSources.map { source ->
            Hoster(
                hosterUrl = source.file,
                hosterName = source.label ?: source.file.toHttpUrlOrNull()?.host ?: "Video",
                internalData = subtitles,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl.toHttpUrl()
        val subtitles = hoster.internalData.parseAs<List<PlayerTrackDto>>().map { Track(it.file, it.label.orEmpty()) }
        return when {
            url.host == BUNNY_HOST -> {
                val playlist = client.get(url).useAsJsoup().selectFirst("source[src*=.m3u8]") ?: return emptyList()
                hlsVideos(playlist.absUrl("src"), subtitles, referer = "https://$BUNNY_HOST/")
            }
            url.host.endsWith(CLOUDFLARE_HOST) -> hlsVideos(url.resolve("manifest/video.m3u8").toString(), subtitles).map { it.asDash() }
            url.encodedPath.endsWith(".m3u8") -> hlsVideos(hoster.hosterUrl, subtitles)
            else -> listOf(
                Video(
                    videoUrl = hoster.hosterUrl,
                    videoTitle = hoster.hosterUrl.qualityOr("Video"),
                    headers = headers.forHost(url.host),
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    // This host only lets browsers in from its own site
    private fun Headers.forHost(host: String): Headers = if (host == PAWCHIVE_HOST) newBuilder().set("Referer", PAWCHIVE_REFERER).build() else this

    private suspend fun hlsVideos(url: String, subtitles: List<Track>, referer: String = ""): List<Video> {
        // PlaylistUtils would list a refused playlist as a video
        client.get(url, playlistUtils.generateMasterHeaders(headers, referer)).close()
        return playlistUtils.extractFromHls(
            playlistUrl = url,
            referer = referer,
            videoNameGen = { quality -> if (quality == "Video") url.qualityOr(quality) else quality },
            subtitleList = subtitles,
        )
    }

    // The app's FFmpeg can't resume fMP4 HLS after a seek
    private fun Video.asDash(): Video = copy(
        videoUrl = HlsDashServer.register(client, headers ?: this@SamatoDenVideos.headers, videoUrl, audioTracks.firstOrNull()?.url),
        audioTracks = emptyList(),
    )

    private fun String.qualityOr(default: String): String = QUALITY_REGEX.find(this)?.value ?: default

    // Episodes saved before version 16.4 hold their video url
    private fun SEpisode.legacyDto(): LegacyEpisodeDto? {
        if (!url.startsWith(LEGACY_EPISODE_PREFIX)) return null
        val payload = Base64.decode(url.removePrefix(LEGACY_EPISODE_PREFIX), Base64.URL_SAFE)
        return String(payload).parseAs()
    }

    companion object {
        private const val PAGE_SIZE = 30
        private const val PAWCHIVE_HOST = "file.pawchive.pw"
        private const val PAWCHIVE_REFERER = "https://pawchive.pw/"
        private const val LEGACY_EPISODE_PREFIX = "samatoden://video/"

        private val QUALITY_REGEX = Regex("""(?<!\d)\d{3,4}p(?![a-z])""")
    }
}
