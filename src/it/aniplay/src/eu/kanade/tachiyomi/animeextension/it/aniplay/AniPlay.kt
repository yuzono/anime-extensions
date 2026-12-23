package eu.kanade.tachiyomi.animeextension.it.aniplay

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.AnimeInfoDto
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.EpisodeDto
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.LatestItemDto
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.PopularAnimeDto
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.PopularResponseDto
import eu.kanade.tachiyomi.animeextension.it.aniplay.dto.VideoDto
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AniPlay :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int) = GET("$API_URL/advancedSearch?sort=7&page=$page&origin=,,,,,,", headers)

    private fun popularParse(response: Response): AnimesPage {
        val parsed = response.parseAs<PopularResponseDto>()
        val animes = parsed.data.map(PopularAnimeDto::toSAnime)
        return AnimesPage(animes, parsed.pagination.hasNextPage)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestRequest(page: Int) = GET("$API_URL/latest-episodes?page=$page&type=All")

    private fun latestParse(response: Response): AnimesPage {
        val items = response.parseAs<List<LatestItemDto>>()
        val animes = items.mapNotNull { it.serie.firstOrNull()?.toSAnime() }
        return AnimesPage(animes, items.size == 20)
    }

    // =============================== Search ===============================
    override fun getFilterList() = AniPlayFilters.FILTER_LIST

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
            return client.newCall(GET("$baseUrl/series/$id"))
                .awaitSuccess()
                .use(::searchAnimeByIdParse)
        }

        return searchAnimes(page, query, filters)
    }

    private suspend fun searchAnimes(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchAnimeByIdParse(response: Response): AnimesPage {
        val details = detailsParse(response).apply {
            setUrlWithoutDomain(response.request.url.toString())
            initialized = true
        }

        return AnimesPage(listOf(details), false)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = AniPlayFilters.getSearchParameters(filters)
        val url = "$API_URL/advancedSearch".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("origin", ",,,,,,")
            .addQueryParameter("sort", params.order)
            .addIfNotBlank("_q", query)
            .addIfNotBlank("genres", params.genres)
            .addIfNotBlank("country", params.countries)
            .addIfNotBlank("types", params.types)
            .addIfNotBlank("studios", params.studios)
            .addIfNotBlank("status", params.status)
            .addIfNotBlank("subbed", params.languages)
            .build()

        return GET(url, headers)
    }

    private fun searchParse(response: Response) = popularParse(response)

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) {
            client.newCall(detailsRequest(anime)).awaitSuccess().use(::detailsParse).apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use(::episodesParse)
        } else {
            episodes
        },
    )

    private fun detailsRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun detailsParse(response: Response) = SAnime.create().apply {
        val script = response.getPageScript()
        val jsonString = script.substringAfter("{serie:").substringBefore(",tags") + "}"
        val parsed = jsonString.fixJsonString().parseAs<AnimeInfoDto>()

        title = parsed.title
        genre = parsed.genres.joinToString { it.name }
        artist = parsed.studios.joinToString { it.name }
        thumbnail_url = parsed.thumbnailUrl
        status = when (parsed.status) {
            "Completato" -> SAnime.COMPLETED
            "In corso" -> SAnime.ONGOING
            "Sospeso" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }

        description = buildString {
            parsed.description?.also {
                append(it, "\n\n")
            }

            listOf(
                "Titolo Alternativo" to parsed.alternative,
                "Origine" to parsed.origin,
                "Giorno di lancio" to parsed.release_day,
            ).forEach { (title, value) ->
                if (value != null) append(title, ": ", value, "\n")
            }
        }
    }

    // ============================== Episodes ==============================
    private fun episodeRequest(anime: SAnime) = GET(baseUrl + anime.url, headers)

    private fun episodesParse(response: Response): List<SEpisode> {
        val script = response.getPageScript()
        val jsonString = script.substringAfter(",episodes:").substringBefore("]},") + "]"
        val parsed = jsonString.fixJsonString().parseAs<List<EpisodeDto>>()

        return parsed.map {
            SEpisode.create().apply {
                episode_number = it.number?.toFloatOrNull() ?: 1F
                url = "/watch/${it.id}"
                name = it.title ?: "Episodio ${it.number}"
                date_upload = it.release_date.toDate()
            }
        }.reversed()
    }

    // ============================ Video Links =============================
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(videoRequest(episode)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videoRequest(episode: SEpisode) = GET(baseUrl + episode.url, headers)

    private fun videosParse(response: Response): List<Video> {
        val script = response.getPageScript()
        val jsonString = script.substringAfter("{episode:").substringBefore(",views") + "}"
        val videoUrl = jsonString.fixJsonString().parseAs<VideoDto>().videoLink

        return when {
            videoUrl.contains(".m3u8") -> playlistUtils.extractFromHls(videoUrl)
            else -> listOf(Video(videoUrl = videoUrl, videoTitle = "Default", headers = headers))
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    private fun HttpUrl.Builder.addIfNotBlank(query: String, value: String) = apply {
        if (value.isNotBlank()) {
            addQueryParameter(query, value)
        }
    }

    // {key:"value"} -> {"key":"value"}
    private fun String.fixJsonString() = replace(WRONG_KEY_REGEX) {
        "\"${it.groupValues[1]}\":${it.groupValues[2]}"
    }

    private fun Response.getPageScript() = asJsoup().selectFirst("script:containsData(const data = )")!!.data()

    private fun String?.toDate(): Long {
        if (this == null) return 0L
        return runCatching { DATE_FORMATTER.parse(trim())?.time }
            .getOrNull() ?: 0L
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private const val API_URL = "https://api.aniplay.co/api/series"

        private val WRONG_KEY_REGEX by lazy { Regex("""([a-zA-Z_]+):\s?(["0-9ftn\[{]+)""") }

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)
        }

        private const val PREF_QUALITY_KEY = "pref_quality_key"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "540p", "480p", "360p", "244p", "144p")
    }
}
