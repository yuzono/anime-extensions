package eu.kanade.tachiyomi.animeextension.ru.anixart

import aniyomi.lib.kodikextractor.KodikExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody
import okhttp3.Response

@Source
abstract class Anixart : AniSource() {

    override val supportsLatest = true

    private val apiUrl = "https://api.anixart.tv"

    private val kodikExtractor by lazy { KodikExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = catalog(page, FilterRequest(sort = SORT_POPULAR))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = catalog(page, FilterRequest(sort = SORT_LAST_UPDATE))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            return apiPost("/search/releases/${page - 1}", SearchRequest(query.trim(), 0).toJsonRequestBody())
                .parseAs<CatalogResponse>()
                .toAnimesPage()
        }
        val body = FilterRequest(
            sort = filters.firstInstanceOrNull<SortFilter>()?.toApiValue() ?: SORT_POPULAR,
            genres = filters.firstInstanceOrNull<GenreFilter>()?.selectedValues()?.takeIf { it.isNotEmpty() },
            categoryId = filters.firstInstanceOrNull<TypeFilter>()?.toApiValue(),
            statusId = filters.firstInstanceOrNull<StatusFilter>()?.toApiValue(),
            startYear = filters.firstInstanceOrNull<YearFromFilter>()?.state?.trim()?.toIntOrNull(),
            endYear = filters.firstInstanceOrNull<YearToFilter>()?.state?.trim()?.toIntOrNull(),
        )
        return catalog(page, body)
    }

    private suspend fun catalog(page: Int, body: FilterRequest): AnimesPage = apiPost("/filter/${page - 1}", body.toJsonRequestBody())
        .parseAs<CatalogResponse>()
        .toAnimesPage()

    private fun CatalogResponse.toAnimesPage(): AnimesPage = AnimesPage(
        animes = content.mapNotNull { it.toSAnimeOrNull() },
        hasNextPage = content.size >= PAGE_SIZE,
    )

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Фильтры не работают при текстовом поиске"),
        TypeFilter(),
        StatusFilter(),
        GenreFilter(),
        YearFromFilter(),
        YearToFilter(),
        SortFilter(),
    )

    // ========================= Details & Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val release = if (fetchDetails) {
            apiGet("/release/${anime.url}").parseAs<ReleaseResponse>().release.toSAnime()
        } else {
            anime
        }
        return SAnimeUpdate(release, if (fetchEpisodes) fetchEpisodes(anime) else episodes)
    }

    // Each dubbing carries the whole series, so one episode list serves them all and
    // the dubbings become hosters of every episode.
    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val types = apiGet("/episode/${anime.url}").parseAs<TypesResponse>().types
        val count = types.maxOfOrNull { it.episodesCount } ?: 0
        return (count downTo 1).map { number ->
            SEpisode.create().apply {
                url = "${anime.url}|$number"
                name = "Серия $number"
                episode_number = number.toFloat()
            }
        }
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/release/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String = "$baseUrl/release/${episode.url.substringBefore('|')}"

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val release = runCatching {
            apiGet("/release/${anime.url}").parseAs<ReleaseResponse>().release
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        } ?: return emptyList()
        return listOfNotNull(
            release.relatedReleases.mapNotNull { it.toSAnimeOrNull() }
                .takeIf { it.isNotEmpty() }
                ?.let { Related("Связанные", it) },
            release.recommendedReleases.mapNotNull { it.toSAnimeOrNull() }
                .takeIf { it.isNotEmpty() }
                ?.let { Related("Рекомендации", it) },
        )
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val releaseId = episode.url.substringBefore('|')
        val number = episode.url.substringAfter('|')
        val types = apiGet("/episode/$releaseId").parseAs<TypesResponse>().types
        return types.map { type ->
            Hoster(
                hosterName = type.name ?: "Anixart",
                internalData = "$releaseId|${type.id}|$number",
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split('|')
        if (parts.size != 3) return emptyList()
        val (releaseId, typeId, rawNumber) = parts
        val number = rawNumber.toFloatOrNull() ?: return emptyList()
        val sources = apiGet("/episode/$releaseId/$typeId").parseAs<SourcesResponse>().sources

        val videos = mutableListOf<Video>()
        for (source in sources) {
            val episodes = runCatching {
                apiGet("/episode/$releaseId/$typeId/${source.id}").parseAs<EpisodesResponse>().episodes
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                emptyList()
            }
            for (episode in episodes) {
                val url = episode.url?.takeIf { it.isNotBlank() } ?: continue
                if (episode.number() != number || isRetiredPlayer(source.name, url)) continue
                videos += try {
                    resolvePlayer(source.name, url, episode.iframe, number)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }
        return videos.distinctBy { it.videoUrl }
    }

    private suspend fun resolvePlayer(playerName: String?, url: String, iframe: Boolean, number: Float): List<Video> {
        val name = playerName ?: "Anixart"
        val playerHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        if (iframe || !PLAYABLE_EXTENSION.containsMatchIn(url)) {
            val host = url.toHttpUrlOrNull()?.host.orEmpty()
            return when {
                "kodik" in host -> kodikExtractor.videosFromUrl(url, prefix = name)
                "libria" in host -> parseLibriaVideos(client.get(url).bodyString(), number, name, playerHeaders)
                "ashdi" in host -> parseAshdiVideo(client.get(url).bodyString(), name, playerHeaders)
                else -> universalExtractor.videosFromUrl(url, playerHeaders, prefix = name)
            }
        }
        val kind = when {
            url.contains(".mp4", ignoreCase = true) -> "MP4"
            url.contains(".mpd", ignoreCase = true) -> "DASH"
            else -> "HLS"
        }
        return listOf(Video(videoUrl = url, videoTitle = "$name ($kind)", headers = playerHeaders))
    }

    private fun isRetiredPlayer(name: String?, url: String): Boolean {
        val player = name.orEmpty().lowercase()
        val address = url.lowercase()
        return player == "cvh" || player == "sibnet" ||
            "yummyani.me" in address || "sibnet.ru" in address
    }

    // ============================= Utilities ==============================

    private suspend fun apiGet(path: String): Response = client.get("$apiUrl$path")

    private suspend fun apiPost(path: String, body: RequestBody): Response = client.post("$apiUrl$path", body)

    companion object {
        private const val PAGE_SIZE = 25
        private const val SORT_LAST_UPDATE = 0
        private const val SORT_POPULAR = 3
        private val PLAYABLE_EXTENSION = Regex("""\.(?:m3u8|mpd|mp4)(?:\?|$)""", RegexOption.IGNORE_CASE)
    }
}
