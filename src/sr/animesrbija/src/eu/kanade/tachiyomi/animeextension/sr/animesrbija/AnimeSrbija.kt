package eu.kanade.tachiyomi.animeextension.sr.animesrbija

import aniyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.AnimeDetailsDto
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.EpisodeVideo
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.EpisodesDto
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.LatestUpdatesDto
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.PagePropsDto
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.SearchAnimeDto
import eu.kanade.tachiyomi.animeextension.sr.animesrbija.dto.SearchPageDto
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy

@Source
abstract class AnimeSrbija : AniSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animes = doc.parseAs<SearchPageDto>().anime.map(::parseAnime)

        val hasNextPage = doc.selectFirst("ul.pagination span.next-page:not(.disabled)") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun popularRequest(page: Int) = GET("$baseUrl/filter?sort=popular&page=$page")

    // ============================== Episodes ==============================
    private fun episodesParse(response: Response): List<SEpisode> {
        val data = response.asJsoup().parseAs<EpisodesDto>()
        return data.episodes.map {
            SEpisode.create().apply {
                setUrlWithoutDomain("/epizoda/${it.slug}")
                name = "Epizoda ${it.number}"
                episode_number = it.number.toFloat()
                if (it.filler) scanlator = "filler"
            }
        }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val links = response.asJsoup().parseAs<EpisodeVideo>().links
        return links.flatMap(::getVideosFromURL)
    }

    private fun getVideosFromURL(url: String): List<Video> {
        val trimmedUrl = url.trim('!')
        return runCatching {
            when {
                "filemoon" in trimmedUrl ->
                    FilemoonExtractor(client).videosFromUrl(trimmedUrl)

                ".m3u8" in trimmedUrl ->
                    listOf(Video(videoUrl = trimmedUrl, videoTitle = "Internal Player"))

                else -> emptyList()
            }
        }.getOrElse { emptyList() }
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val updatedAnime = if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                detailsParse(response).apply { url = anime.url }
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        }
        return SAnimeUpdate(anime = updatedAnime, episodes = updatedEpisodes)
    }

    private fun detailsParse(response: Response): SAnime {
        val anime = response.asJsoup().parseAs<AnimeDetailsDto>().anime

        return SAnime.create().apply {
            setUrlWithoutDomain("/anime/${anime.slug}")
            thumbnail_url = baseUrl + anime.imgPath
            title = anime.title
            status = when (anime.status) {
                "Završeno" -> SAnime.COMPLETED
                "Emituje se" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
            artist = anime.studios.joinToString()
            genre = anime.genres.joinToString()

            description = buildString {
                anime.season?.let { append("Sezona: $it\n") }
                anime.aired?.let { append("Datum: $it\n") }
                anime.subtitle?.let { append("Alternativni naziv: $it\n") }
                anime.desc?.let { append("\n\n$it") }
            }
        }
    }

    // =============================== Search ===============================
    private fun searchParse(response: Response) = popularParse(response)

    override fun getFilterList() = AnimeSrbijaFilters.FILTER_LIST

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = AnimeSrbijaFilters.getSearchParameters(filters)
        val url = buildString {
            append("$baseUrl/filter?page=$page&sort=${params.sortby}")
            if (query.isNotBlank()) append("&search=$query")
            params.parsedCheckboxes.forEach {
                if (it.isNotBlank()) append("&$it")
            }
        }

        return GET(url)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "${PREFIX_SEARCH}$id", filters)
        }

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            return client.newCall(GET("$baseUrl/anime/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)
    }

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestParse(response: Response): AnimesPage {
        val data = response.asJsoup().parseAs<LatestUpdatesDto>()
        val animes = data.animes.map(::parseAnime)
        return AnimesPage(animes, false)
    }

    private fun latestRequest(page: Int) = GET(baseUrl)

    // ============================= Utilities ==============================
    private inline fun <reified T> Document.parseAs(): T {
        val nextData = selectFirst("script#__NEXT_DATA__")!!
            .data()
            .substringAfter(":")
            .substringBeforeLast("},\"page\"") + "}"
        return json.decodeFromString<PagePropsDto<T>>(nextData).data
    }

    private fun parseAnime(item: SearchAnimeDto): SAnime = SAnime.create().apply {
        setUrlWithoutDomain("/anime/${item.slug}")
        thumbnail_url = baseUrl + item.imgPath
        title = item.title
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
