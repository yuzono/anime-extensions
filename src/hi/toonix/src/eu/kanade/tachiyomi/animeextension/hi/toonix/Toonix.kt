package eu.kanade.tachiyomi.animeextension.hi.toonix

import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class Toonix : AniSource() {

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =============================== Catalog ==============================

    // The shows and movies pages each list the whole catalog at once
    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(catalog(SHOWS), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            val segments = url.pathSegments
            if (url.host != baseUrl.toHttpUrl().host || segments.size < 2 || segments[0] !in listOf("show", "title")) {
                throw Exception("Unsupported url")
            }
            val anime = SAnime.create().apply { this.url = "/${segments[0]}/${segments[1]}" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }

        val paths = when (filters.firstInstanceOrNull<TypeFilter>()?.state ?: 0) {
            1 -> listOf(SHOWS)
            2 -> listOf(MOVIES)
            else -> listOf(SHOWS, MOVIES)
        }
        val animes = coroutineScope { paths.map { async { catalog(it) } }.awaitAll() }.flatten()
        // The site's own search runs in the browser, so the catalog is filtered here
        val words = query.lowercase().split(' ').filter(String::isNotBlank)
        return AnimesPage(animes.filter { anime -> words.all { it in anime.title.lowercase() } }, false)
    }

    private suspend fun catalog(path: String): List<SAnime> = client.get("$baseUrl$path").useAsJsoup()
        .select("a[href^=/show/], a[href^=/title/]")
        .filter { it.attr("href").count { c -> c == '/' } == 2 }
        .distinctBy { it.attr("href") }
        .mapNotNull { element ->
            val image = element.selectFirst("img[alt]") ?: return@mapNotNull null
            SAnime.create().apply {
                url = element.attr("href")
                title = image.attr("alt")
                thumbnail_url = image.absUrl("src")
            }
        }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("The type only applies to text search"),
        TypeFilter(),
    )

    private class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("All", "Shows", "Movies"))

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document, anime) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.title().substringBeforeLast(" · ").ifEmpty { document.selectFirst("h1")!!.text() }
        thumbnail_url = document.selectFirst("img[class*='aspect-[2/3]'][src]")?.absUrl("src")
        description = document.selectFirst("meta[name=description]")?.attr("content")?.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun episodeListParse(document: Document, anime: SAnime): List<SEpisode> {
        val slug = anime.url.trimEnd('/').substringAfterLast('/')
        if (anime.url.startsWith("/title/")) {
            return listOf(
                SEpisode.create().apply {
                    url = "/watch/$slug"
                    name = "Movie"
                    episode_number = 1F
                },
            )
        }

        // References are "<season>/<episode>", season 0 holding the specials
        val refs = document.extractNextJs<EpisodeRefsDto>()?.episodeRefs.orEmpty()
        return refs.mapNotNull { ref ->
            val (season, episode) = ref.split('/').takeIf { it.size == 2 } ?: return@mapNotNull null
            SEpisode.create().apply {
                url = "/show/$slug/$ref"
                name = if (season == "0") "Special $episode" else "S$season E$episode"
                episode_number = episode.toFloatOrNull() ?: 0F
            }
        }.sortedWith(
            compareByDescending<SEpisode> { it.url.split('/')[3].toIntOrNull() ?: 0 }.thenByDescending { it.episode_number },
        )
    }

    // ============================ Video Links =============================

    // The stream links are signed for a few hours, so they are read again each time
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK).useAsJsoup()
        val player = document.extractNextJs<PlayerDto>() ?: return emptyList()

        val hosters = player.servers.flatMapIndexed { index, server ->
            val versions = server.versions.map { version ->
                hoster(version.label ?: "Server ${index + 1}", TYPE_HLS, version.src)
            }
            val src = server.src?.takeIf { versions.isEmpty() }?.let { src ->
                if (HYDRAX_PATH in src) hoster("Server ${index + 1}", TYPE_HYDRAX, src) else hoster("Server ${index + 1}", TYPE_HLS, src)
            }
            val embed = server.embedSrc?.let { hoster("Abyss", TYPE_EMBED, it) }
            versions + listOfNotNull(src, embed)
        }
        val legacy = player.legacySrc?.let { hoster("Backup", TYPE_HLS, it) }
        return (hosters + listOfNotNull(legacy)).distinctBy { it.internalData }
    }

    private fun hoster(name: String, type: String, src: String): Hoster {
        val url = baseUrl.toHttpUrl().resolve(src)!!.toString()
        return Hoster(hosterUrl = url, hosterName = name, internalData = "$type|$url")
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val type = hoster.internalData.substringBefore('|')
        val url = hoster.internalData.substringAfter('|')
        val prefix = "${hoster.hosterName} - "
        return when (type) {
            TYPE_HLS -> playlistUtils.extractFromHls(url, referer = "$baseUrl/", videoNameGen = { "$prefix$it" })
            TYPE_HYDRAX -> client.get(url).parseAs<QualitiesDto>().qualities.map { quality ->
                Video(videoUrl = quality.src, videoTitle = prefix + (quality.label ?: "Video"), headers = headers)
            }
            TYPE_EMBED -> {
                // Redirects to the Abyss player
                val playerUrl = client.get(url).use { it.request.url.toString() }
                abyssExtractor.videosFromUrl(playerUrl, prefix)
            }
            else -> emptyList()
        }
    }

    override fun List<Video>.sortVideos(): List<Video> = sortedByDescending { video ->
        QUALITY_REGEX.find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    companion object {
        private const val SHOWS = "/tv-shows"
        private const val MOVIES = "/movies"
        private const val HYDRAX_PATH = "/api/hydrax/"

        private const val TYPE_HLS = "hls"
        private const val TYPE_HYDRAX = "hydrax"
        private const val TYPE_EMBED = "embed"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
    }
}
