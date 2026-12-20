package eu.kanade.tachiyomi.animeextension.all.netmovie

import androidx.preference.PreferenceScreen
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
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

@Source
abstract class NetMovie :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4)

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/#/detail/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/#/detail/${episode.url.substringBefore('/')}"

    override suspend fun getPopularAnime(page: Int) = catalogPage("bollywood", page)

    override suspend fun getLatestUpdates(page: Int) = catalogPage("hollywood", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) {
            val category = filters.firstInstanceOrNull<CategoryFilter>()?.toUriPart() ?: "bollywood"
            return catalogPage(category, page)
        }
        val url = API_URL.toHttpUrl().newBuilder()
            .addPathSegments("new-search/movies")
            .addQueryParameter("title", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .build()
        return client.get(url).parseAs<CatalogResponse>().toAnimesPage(page)
    }

    override fun getFilterList() = getFilters()

    private suspend fun catalogPage(category: String, page: Int): AnimesPage = client.get("${API_URL}catalog/$category?page=$page&limit=$PAGE_SIZE")
        .parseAs<CatalogResponse>()
        .toAnimesPage(page)

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val movieId = anime.url
        val item = fetchMovie(movieId)
        val details = if (fetchDetails) {
            (item.toSAnime() ?: throw Exception("Missing title for $movieId")).apply {
                url = movieId
                initialized = true
            }
        } else {
            anime
        }
        return SAnimeUpdate(
            anime = details,
            episodes = if (fetchEpisodes) episodeList(movieId, item) else episodes,
        )
    }

    private suspend fun fetchMovie(movieId: String): MovieItem = client.get("${API_URL}movies/$movieId")
        .parseAs<MovieDetailResponse>()
        .result

    private suspend fun episodeList(movieId: String, item: MovieItem): List<SEpisode> {
        val embedUrl = item.iframePlayerUrl()
        if (item.isMovie || embedUrl == null) {
            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie"
                    episode_number = 1f
                    url = movieId
                },
            )
        }

        val seasons = loadEmbed(embedUrl).playlist
        // Numbers continue across seasons so they stay unique and in order
        var offset = 0f
        return seasons.flatMapIndexed { seasonIndex, season ->
            val seasonTitle = season.title?.takeIf { it.isNotBlank() } ?: "Season ${seasonIndex + 1}"
            val seasonEpisodes = season.folder.orEmpty().mapIndexed { index, entry ->
                val number = entry.episodeKey(index)
                SEpisode.create().apply {
                    name = "$seasonTitle - ${entry.title?.takeIf { it.isNotBlank() } ?: "Episode $number"}"
                    episode_number = offset + (number.toFloatOrNull() ?: (index + 1).toFloat())
                    url = "$movieId/$seasonIndex/$number"
                }
            }
            offset = maxOf(offset, seasonEpisodes.maxOfOrNull { it.episode_number } ?: offset)
            seasonEpisodes
        }.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split('/', limit = 3)
        val item = fetchMovie(parts[0])

        if (parts.size < 3) {
            return item.player.mapIndexedNotNull { index, player ->
                val url = player.url ?: return@mapIndexedNotNull null
                val type = when {
                    player.source.equals("m3u8", ignoreCase = true) || ".m3u8" in url -> TYPE_HLS
                    player.source.equals("iframe", ignoreCase = true) -> TYPE_IFRAME
                    else -> return@mapIndexedNotNull null
                }
                val label = "Player ${player.server ?: (index + 1)}"
                val translator = player.translator?.takeIf { it.isNotBlank() }
                Hoster(
                    hosterUrl = url,
                    hosterName = when {
                        translator == null -> label
                        translator.startsWith("Player") -> translator
                        else -> "$label ($translator)"
                    },
                    internalData = HosterData(type).toJsonString(),
                )
            }
        }

        // Series episodes are found again in a fresh playlist: its file tokens don't last
        val seasonIndex = parts[1].toInt()
        val number = parts[2]
        val embedUrl = item.iframePlayerUrl() ?: return emptyList()
        val embed = loadEmbed(embedUrl)
        val entry = embed.playlist.getOrNull(seasonIndex)?.folder
            ?.withIndex()
            ?.firstOrNull { (index, it) -> it.episodeKey(index) == number }
            ?.value
            ?: return emptyList()
        val files = entry.folder?.takeIf { it.isNotEmpty() } ?: listOf(entry)
        return files.mapIndexedNotNull { index, file ->
            val path = file.file?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            Hoster(
                hosterUrl = embedUrl,
                hosterName = file.title?.takeIf { it.isNotBlank() && file !== entry } ?: "Player ${index + 1}",
                internalData = HosterData(TYPE_FILE, embed.key, path).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        return when (data.type) {
            TYPE_HLS -> playlistUtils.extractFromHls(hoster.hosterUrl, referer = "$baseUrl/")
            TYPE_IFRAME -> {
                val embed = loadEmbed(hoster.hosterUrl)
                // Keep the audio tracks that load; fail only when none does
                var error: Exception? = null
                val videos = embed.playlist.flatMap { item ->
                    val file = item.file?.takeIf { it.isNotBlank() } ?: return@flatMap emptyList()
                    try {
                        streamVideos(embed.url, embed.key, file, item.title)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = error ?: e
                        emptyList()
                    }
                }
                error?.takeIf { videos.isEmpty() }?.let { throw it }
                videos
            }
            TYPE_FILE -> streamVideos(hoster.hosterUrl, data.key!!, data.file!!, null)
            else -> emptyList()
        }
    }

    private fun MovieItem.iframePlayerUrl() = player.firstOrNull { it.url != null && it.source.equals("iframe", ignoreCase = true) }?.url

    private class Embed(val url: String, val key: String, val playlist: List<PlaylistItem>)

    private suspend fun loadEmbed(embedUrl: String): Embed {
        val embedHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .build()
        val html = client.get(embedUrl, embedHeaders, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val key = KEY_REGEX.find(html)?.groupValues?.get(1) ?: throw Exception("Player key not found")
        val file = FILE_REGEX.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: throw Exception("Player playlist not found")
        val playlistUrl = embedUrl.toHttpUrl().resolve(file) ?: throw Exception("Invalid playlist url: $file")
        val playlist = client.post(playlistUrl, playerHeaders(embedUrl, key), FormBody.Builder().build())
            .parseAs<List<JsonElement>>()
            .toPlaylist()
        return Embed(embedUrl, key, playlist)
    }

    private suspend fun streamVideos(embedUrl: String, key: String, file: String, title: String?): List<Video> {
        val url = embedUrl.toHttpUrl().resolve("/playlist/${file.removePrefix("~")}.txt")!!
        val streamUrl = client.post(url, playerHeaders(embedUrl, key), FormBody.Builder().build())
            .use { it.body.string().trim() }
        if (!streamUrl.startsWith("http")) throw Exception("No stream url from the player")
        return playlistUtils.extractFromHls(
            playlistUrl = streamUrl,
            referer = embedUrl,
            videoNameGen = { quality -> if (title.isNullOrBlank()) quality else "$title - $quality" },
        )
    }

    private fun playerHeaders(embedUrl: String, key: String): Headers = headers.newBuilder()
        .set("Referer", embedUrl)
        .set("X-CSRF-TOKEN", key)
        .set("X-Requested-With", "XMLHttpRequest")
        .build()

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { it.hosterName.contains(server, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = SERVERS,
            entryValues = SERVERS,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    companion object {
        private const val API_URL = "https://mapi.elochkaigolochla.com/api/v1/"
        private const val PAGE_SIZE = 20

        private const val TYPE_HLS = "hls"
        private const val TYPE_IFRAME = "iframe"
        private const val TYPE_FILE = "file"

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Player 1"
        private val SERVERS = listOf("Player 1", "Player 2")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = listOf("1080", "720", "480", "360")

        private val KEY_REGEX = Regex(""""key"\s*:\s*"([^"]+)"""")
        private val FILE_REGEX = Regex(""""file"\s*:\s*"([^"]+)"""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
    }
}
