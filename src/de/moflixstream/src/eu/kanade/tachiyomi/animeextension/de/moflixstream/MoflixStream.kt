package eu.kanade.tachiyomi.animeextension.de.moflixstream

import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import eu.kanade.tachiyomi.animeextension.de.moflixstream.extractors.VidaraExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class MoflixStream :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    private val preferences by getPreferencesLazy()

    private val apiUrl get() = "$baseUrl/api/v1"

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int) = channel("movies", "popularity:desc", page)

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int) = channel("now-playing", null, page)

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmed = query.trim()
        titleIdFromWebUrl(trimmed)?.let { id ->
            val anime = fetchTitle(id).title.toSAnime(baseUrl)
            return AnimesPage(listOf(anime), false)
        }

        if (trimmed.isEmpty()) {
            val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "movies"
            val sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: "popularity:desc"
            return channel(type, sort, page)
        }

        // The site's /search endpoint is always behind a Cloudflare challenge, while the
        // channels accept a query and match it against the title and the original title.
        val (movies, series) = coroutineScope {
            val movies = async { channelPage("movies", "popularity:desc", page, trimmed) }
            val series = async { channelPage("series", "popularity:desc", page, trimmed) }
            movies.await() to series.await()
        }
        val animes = movies.data.zip(series.data) { movie, show -> listOf(movie, show) }.flatten() +
            movies.data.drop(series.data.size) +
            series.data.drop(movies.data.size)
        return AnimesPage(
            animes.map { it.toSAnime(baseUrl) },
            movies.nextPage != null || series.nextPage != null,
        )
    }

    private fun titleIdFromWebUrl(query: String): String? {
        val url = query.toHttpUrlOrNull() ?: return null
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host.removePrefix("www.")) return null
        val segments = url.pathSegments
        if (segments.firstOrNull() != "titles") throw Exception("Unsupported url")
        return segments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: throw Exception("Unsupported url")
    }

    override fun getFilterList() = moflixFilters()

    private suspend fun channel(slug: String, order: String?, page: Int): AnimesPage {
        val pagination = channelPage(slug, order, page)
        return AnimesPage(pagination.data.map { it.toSAnime(baseUrl) }, pagination.nextPage != null)
    }

    private suspend fun channelPage(slug: String, order: String?, page: Int, query: String? = null): PaginationDto<TitleDto> {
        val url = "$apiUrl/channel".toHttpUrl().newBuilder()
            .addPathSegment(slug)
            .addQueryParameter("returnContentOnly", "true")
            .apply { order?.let { addQueryParameter("order", it) } }
            .apply { query?.let { addQueryParameter("query", it) } }
            .addQueryParameter("paginate", "simple")
            .addQueryParameter("perPage", "30")
            .addQueryParameter("page", page.toString())
            .build()
        return client.get(url).parseAs<ChannelDto>().pagination
    }

    // =========================== Anime Details ============================
    override fun getAnimeUrl(anime: SAnime): String {
        val slug = anime.title.lowercase().replace(SLUG_REGEX, "-").trim('-').ifEmpty { "-" }
        return "$baseUrl/titles/${titleId(anime.url)}/$slug"
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val page = fetchTitle(titleId(anime.url))
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                page.title.toSAnime(baseUrl).apply {
                    url = anime.url
                    initialized = true
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeList(anime, page) else episodes,
        )
    }

    private suspend fun fetchTitle(id: String): TitlePageDto {
        val url = "$apiUrl/titles".toHttpUrl().newBuilder()
            .addPathSegment(id)
            .addQueryParameter("load", "genres,seasons,primaryVideo")
            .build()
        return client.get(url).parseAs<TitlePageDto>()
    }

    // ============================== Episodes ==============================
    override fun getEpisodeUrl(episode: SEpisode): String {
        val segments = (baseUrl + episode.url).toHttpUrl().pathSegments
        val titleId = segments.getOrNull(segments.indexOf("titles") + 1)
        val season = segments.getOrNull(segments.indexOf("seasons") + 1)
        val number = segments.getOrNull(segments.indexOf("episodes") + 1)
        return if ("seasons" in segments && "episodes" in segments) {
            "$baseUrl/titles/$titleId/-/season/$season/episode/$number"
        } else {
            "$baseUrl/titles/$titleId/-"
        }
    }

    private suspend fun episodeList(anime: SAnime, page: TitlePageDto): List<SEpisode> {
        val title = page.title
        if (!title.isSeries) {
            if (!title.hasVideo) return emptyList()
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Film"
                    episode_number = 1F
                    date_upload = dateFormat.tryParse(title.releaseDate)
                },
            )
        }

        val seasons = buildList {
            page.seasons?.let { addAll(it.data) }
            var nextPage = page.seasons?.nextPage
            while (nextPage != null) {
                val pagination = client.get("$apiUrl/titles/${title.id}/seasons?perPage=8&page=$nextPage")
                    .parseAs<SeasonPageDto>().pagination
                addAll(pagination.data)
                nextPage = pagination.nextPage
            }
        }.map { it.number }.distinct().sortedDescending()

        // One season at a time: the site answers bursts of requests with a Cloudflare challenge.
        return seasons.flatMap { season ->
            seasonEpisodes(title.id, season)
                .filter { it.primaryVideo != null }
                .sortedByDescending { it.episodeNumber }
                .map { it.toSEpisode(title.id, season) }
        }
    }

    private suspend fun seasonEpisodes(titleId: Long, season: Int): List<EpisodeDto> = buildList {
        var page: Int? = 1
        while (page != null) {
            val pagination = client.get("$apiUrl/titles/$titleId/seasons/$season/episodes?perPage=100&page=$page")
                .parseAs<EpisodePageDto>().pagination
            addAll(pagination.data)
            page = pagination.nextPage
        }
    }

    private fun EpisodeDto.toSEpisode(titleId: Long, season: Int) = SEpisode.create().apply {
        val number = episodeNumber
        url = "/api/v1/titles/$titleId/seasons/$season/episodes/$number?load=videos,compactCredits,primaryVideo"
        episode_number = number.toFloat()
        val episodeName = this@toSEpisode.name?.takeIf { it.isNotBlank() && it != "Folge $number" && it != "Episode $number" }
        name = "Staffel $season Folge $number" + (episodeName?.let { ": $it" } ?: "")
        date_upload = dateFormat.tryParse(releaseDate)
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val page = client.get(baseUrl + episode.url).parseAs<VideoPageDto>()
        val enabled = preferences.getStringSet(PREF_SERVERS_KEY, PREF_SERVERS_DEFAULT)!!

        val servers = (page.episode ?: page.title)?.videos.orEmpty()
            .distinctBy { it.src }
            .mapNotNull { video ->
                val url = video.src?.toHttpUrlOrNull() ?: return@mapNotNull null
                val server = serverOf(url.host) ?: return@mapNotNull null
                if (server.key !in enabled) return@mapNotNull null
                Triple(server, url.toString(), video.language)
            }

        return servers.groupBy { it.first }.flatMap { (server, videos) ->
            videos.mapIndexed { index, (_, url, lang) ->
                val number = if (videos.size > 1) " ${index + 1}" else ""
                val language = lang?.takeIf { it.isNotBlank() && it != "de" }?.let { " [${it.uppercase()}]" } ?: ""
                Hoster(
                    hosterUrl = url,
                    hosterName = server.label + number + language,
                    internalData = server.key,
                )
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
        return sortedByDescending { it.internalData == preferred }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        return when (hoster.internalData) {
            Server.VIDARA.key -> vidaraExtractor.videosFromUrl(url)
            Server.BYSE.key -> withContext(Dispatchers.IO) { filemoonExtractor.videosFromUrl(url.toEmbedUrl(), "Byse - ", headers) }
            Server.STREAMTAPE.key -> withContext(Dispatchers.IO) { streamtapeExtractor.videosFromUrl(url) }
            Server.UQLOAD.key -> uqloadExtractor.videosFromUrl(url)
            else -> emptyList()
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamtapeExtractor by lazy { StreamTapeExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    private enum class Server(val key: String, val label: String) {
        VIDARA("vidara", "Vidara"),
        BYSE("byse", "Byse"),
        STREAMTAPE("stape", "Streamtape"),
        UQLOAD("uqload", "Uqload"),
    }

    // The API names every embed "Mirror <n>", so the server is told apart by its host. Match the
    // start of the domain name (the label before the TLD): Byse and Streamtape rotate hosts such as
    // bysezejataos.com, while a lookalike subdomain such as vidara.example.com must not count.
    private fun serverOf(host: String): Server? {
        if (host == "moflix-stream.link") return Server.BYSE
        val domain = host.substringBeforeLast('.').substringAfterLast('.')
        return when {
            domain.startsWith("vidara") -> Server.VIDARA
            domain.startsWith("byse") || domain.startsWith("filemoon") -> Server.BYSE
            domain.startsWith("streamtape") -> Server.STREAMTAPE
            domain.startsWith("uqload") -> Server.UQLOAD
            else -> null
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Bevorzugter Server",
            summary = "%s",
            entries = Server.entries.map { it.label },
            entryValues = Server.entries.map { it.key },
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Bevorzugte Qualität",
            summary = "%s",
            entries = PREF_QUALITY_VALUES,
            entryValues = PREF_QUALITY_VALUES,
        )
        screen.addSetPreference(
            key = PREF_SERVERS_KEY,
            default = PREF_SERVERS_DEFAULT,
            title = "Server auswählen",
            summary = "Nur die ausgewählten Server werden angezeigt",
            entries = Server.entries.map { it.label },
            entryValues = Server.entries.map { it.key },
        )
    }

    // ============================= Utilities ==============================
    // Older entries may hold an encoded ID instead of a number; the API still resolves those.
    private fun titleId(url: String): String {
        val segments = (baseUrl + url).toHttpUrl().pathSegments
        return segments[segments.indexOf("titles") + 1]
    }

    companion object {
        // Kept as the stored anime URL, so entries already in libraries stay matched.
        private const val TITLE_URL_QUERIES = "load=images,genres,productionCountries,keywords,videos,primaryVideo,seasons,compactCredits"

        fun titleUrl(id: Long) = "/api/v1/titles/$id?$TITLE_URL_QUERIES"

        private val SLUG_REGEX = Regex("[^\\p{L}\\p{N}]+")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "byse"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_VALUES = listOf("1080p", "720p", "480p", "360p")

        private const val PREF_SERVERS_KEY = "enabled_servers"
        private val PREF_SERVERS_DEFAULT = setOf("vidara", "byse", "stape", "uqload")
    }
}
