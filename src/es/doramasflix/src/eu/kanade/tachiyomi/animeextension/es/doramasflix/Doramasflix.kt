package eu.kanade.tachiyomi.animeextension.es.doramasflix

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.graphQLPost
import keiyoushi.utils.parseAs
import keiyoushi.utils.parseGraphQLAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Source
abstract class Doramasflix :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val apiHeaders: Headers
        get() = headers.newBuilder()
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .build()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchDoramas(page, SORT_POPULAR, DoramaFilter(isTVShow = false))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchDoramas(page, SORT_RECENT, DoramaFilter(isTVShow = false))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val data = gql<SearchData, _>(SEARCH_QUERY, SearchVariables(query.trim(), page, PAGE_SIZE))
            val doramas = data.searchFullDoramas
            val movies = data.searchFullMovies
            return AnimesPage(
                doramas.items.map { it.toSAnime(isMovie = false) } + movies.items.map { it.toSAnime(isMovie = true) },
                doramas.pageInfo.hasNextPage || movies.pageInfo.hasNextPage,
            )
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: TYPE_DORAMAS
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()?.ifEmpty { null }
        val sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: SORT_POPULAR
        return when (type) {
            TYPE_MOVIES -> fetchMovies(page, sort, MovieFilter(genreSlug = genre))
            TYPE_VARIETIES -> fetchDoramas(page, sort, DoramaFilter(isTVShow = true, genreSlug = genre))
            else -> fetchDoramas(page, sort, DoramaFilter(isTVShow = false, genreSlug = genre))
        }
    }

    override fun getFilterList() = getDoramasflixFilters()

    private suspend fun fetchDoramas(page: Int, sort: String, filter: DoramaFilter): AnimesPage {
        val data = gql<PaginationDoramaData, _>(PAGINATION_DORAMA_QUERY, DoramaListVariables(page, PAGE_SIZE, sort, filter))
        return data.paginationDorama.toAnimesPage(isMovie = false)
    }

    private suspend fun fetchMovies(page: Int, sort: String, filter: MovieFilter): AnimesPage {
        val data = gql<PaginationMovieData, _>(PAGINATION_MOVIE_QUERY, MovieListVariables(page, PAGE_SIZE, sort, filter))
        return data.paginationMovie.toAnimesPage(isMovie = true)
    }

    private fun MediaPage.toAnimesPage(isMovie: Boolean) = AnimesPage(items.map { it.toSAnime(isMovie) }, pageInfo.hasNextPage)

    // Same url format as earlier versions, so library entries keep matching
    private fun MediaItem.toSAnime(isMovie: Boolean) = SAnime.create().apply {
        url = "/${if (isMovie) PATH_MOVIES else PATH_DORAMAS}/$slug?id=$id"
        title = displayTitle(name, nameEs)
        thumbnail_url = imageUrl(posterPath, poster)
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val (path, slug) = anime.url.pathAndSlug()

        if (path == PATH_MOVIES) {
            val details = if (fetchDetails) {
                gql<MovieDetailsData, _>(MOVIE_DETAILS_QUERY, SlugVariables(slug)).detailMovie
                    ?: throw Exception("Película no encontrada")
            } else {
                null
            }
            val movieEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        url = anime.url
                        name = "Película"
                        episode_number = 1F
                    },
                )
            } else {
                episodes
            }
            return SAnimeUpdate(details?.toSAnime(anime) ?: anime, movieEpisodes)
        }

        val details = gql<DoramaDetailsData, _>(DORAMA_DETAILS_QUERY, SlugVariables(slug)).detailDorama
            ?: throw Exception("Dorama no encontrado")
        return SAnimeUpdate(
            anime = if (fetchDetails) details.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) fetchDoramaEpisodes(details) else episodes,
        )
    }

    private fun DoramaDetails.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = displayTitle(name, nameEs)
        thumbnail_url = imageUrl(posterPath, poster) ?: anime.thumbnail_url
        genre = genres?.mapNotNull { it.name }?.joinToString()
        author = networks?.mapNotNull { it.name }?.joinToString()
        artist = cast?.mapNotNull { it.name }?.take(5)?.joinToString()
        status = when {
            isFinish == true -> SAnime.COMPLETED
            seasons?.any { it.emision == true } == true -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        description = buildDescription(overview, originalName?.takeIf { it != name }, firstAirDate)
        initialized = true
    }

    private fun MovieDetails.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = displayTitle(name, nameEs)
        thumbnail_url = imageUrl(posterPath, poster) ?: anime.thumbnail_url
        genre = genres?.mapNotNull { it.name }?.joinToString()
        author = networks?.mapNotNull { it.name }?.joinToString()
        artist = cast?.mapNotNull { it.name }?.take(5)?.joinToString()
        status = SAnime.COMPLETED
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildDescription(overview, null, releaseDate)
        initialized = true
    }

    private fun buildDescription(overview: String?, originalName: String?, date: String?) = buildString {
        overview?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it) }
        originalName?.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append("\n\n")
            append("Nombre original: ", it)
        }
        date?.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(if (originalName.isNullOrBlank()) "\n\n" else "\n")
            append("Estreno: ", it)
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchDoramaEpisodes(details: DoramaDetails): List<SEpisode> {
        val now = System.currentTimeMillis()
        val seasons = details.seasons.orEmpty().map { it.seasonNumber }.distinct().sorted()
        return seasons.flatMap { season ->
            fetchSeasonEpisodes(details.id, season)
        }.map { it.toSEpisode(now) }.reversed()
    }

    private suspend fun fetchSeasonEpisodes(serieId: String, season: Int): List<EpisodeItem> {
        val items = mutableListOf<EpisodeItem>()
        var page = 1
        do {
            val data = gql<EpisodesData, _>(EPISODES_QUERY, EpisodesVariables(serieId, season, page, EPISODES_PAGE_SIZE)).paginationEpisode
            items += data.items
            page++
        } while (data.pageInfo.hasNextPage && data.items.isNotEmpty())
        return items.sortedBy { it.episodeNumber ?: 0 }
    }

    private fun EpisodeItem.toSEpisode(now: Long) = SEpisode.create().apply {
        val season = seasonNumber ?: 1
        val number = episodeNumber ?: 0
        url = "/episodios/$slug"
        val title = (nameEs ?: this@toSEpisode.name)?.trim()
        name = buildString {
            append("T$season - E$number")
            // Titles such as "Goblin 1x1" only repeat the numbering
            if (!title.isNullOrEmpty() && !title.endsWith("${season}x$number")) append(" - ", title)
        }
        episode_number = number.toFloat()
        val date = airDate?.toLongOrNull()
        date_upload = date ?: 0L
        if (date != null && date > now) scanlator = "Próximamente"
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (path, slug) = episode.url.pathAndSlug()
        val links = if (path == PATH_MOVIES) {
            val id = gql<MovieIdData, _>(MOVIE_ID_QUERY, SlugVariables(slug)).detailMovie?.id
                ?: throw Exception("Película no encontrada")
            gql<MovieLinksData, _>(MOVIE_LINKS_QUERY, IdVariables(id)).getMovieLinks
        } else {
            val id = gql<EpisodeDetailsData, _>(EPISODE_ID_QUERY, SlugVariables(slug)).detailEpisode?.id
                ?: throw Exception("Episodio no encontrado")
            gql<EpisodeLinksData, _>(EPISODE_LINKS_QUERY, IdVariables(id)).getEpisodeLinks
        }

        return links?.linksOnline.orEmpty().mapNotNull { item ->
            val embedUrl = item.link?.let(::decodeLink) ?: return@mapNotNull null
            val server = serverName(embedUrl) ?: return@mapNotNull null
            val lang = LANGUAGES[item.lang] ?: item.lang?.let { "[$it]" }.orEmpty()
            Hoster(
                hosterUrl = embedUrl,
                hosterName = "$lang $server".trim(),
                internalData = lang,
            )
        }.distinctBy { it.hosterUrl }
    }

    /** Links are `https://embedshortener.co/e/<jwt>`, whose payload holds the base64 embed url. */
    private fun decodeLink(link: String): String? {
        val url = link.toHttpUrlOrNull() ?: return null
        val segments = url.pathSegments
        val parts = segments.getOrNull(1)?.split('.')
        if (segments.size != 2 || segments[0] != "e" || parts?.size != 3) return link
        val token = parts[1]
        return runCatching {
            val payload = String(Base64.decode(token, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            String(Base64.decode(payload.parseAs<LinkToken>().link, Base64.DEFAULT))
        }.getOrNull()?.takeIf { it.toHttpUrlOrNull() != null }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val lang = hoster.internalData
        val host = url.toHttpUrl().host.lowercase()
        return when (serverName(url)) {
            SERVER_VOE -> VoeExtractor(client, headers).videosFromUrl(url, "$lang $SERVER_VOE: ")
            SERVER_OKRU -> OkruExtractor(client).videosFromUrl(url, prefix = "$lang $SERVER_OKRU: ")
            SERVER_FILEMOON -> withContext(Dispatchers.IO) { FilemoonExtractor(client).videosFromUrl(url.toEmbedUrl(), prefix = "$lang $SERVER_FILEMOON: ") }
            SERVER_UQLOAD -> UqloadExtractor(client).videosFromUrl(url, prefix = "$lang ")
            SERVER_DOOD -> DoodExtractor(client).videosFromUrl(url, quality = lang)
            SERVER_STREAMTAPE -> StreamTapeExtractor(client).videosFromUrl(url, quality = "$lang $SERVER_STREAMTAPE")
            SERVER_STREAMWISH -> StreamWishExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$lang $SERVER_STREAMWISH: $it" })
            SERVER_VIDHIDE -> VidHideExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$lang $SERVER_VIDHIDE: $it" })
            SERVER_MP4UPLOAD -> Mp4uploadExtractor(client).videosFromUrl(url, headers, prefix = "$lang ")
            SERVER_YOURUPLOAD -> YourUploadExtractor(client).videoFromUrl(url, headers, prefix = "$lang ")
            SERVER_BURSTCLOUD -> BurstCloudExtractor(client).videoFromUrl(url, headers, prefix = "$lang ")
            SERVER_FASTREAM -> FastreamExtractor(client, headers).videosFromUrl(url, prefix = "$lang $SERVER_FASTREAM: ")
            SERVER_UPSTREAM -> UpstreamExtractor(client).videosFromUrl(url, prefix = "$lang ")
            SERVER_STREAMLARE -> StreamlareExtractor(client).videosFromUrl(url, prefix = "$lang ")
            SERVER_VUDEO -> VudeoExtractor(client).videosFromUrl(url, "$lang ")
            SERVER_MIXDROP -> MixDropExtractor(client).videosFromUrl(url, prefix = "$lang ")
            else -> throw Exception("Servidor no soportado: $host")
        }
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    /** Returns the display name of a supported server, or null for hosts no extractor can read. */
    private fun serverName(url: String): String? {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return null
        return when {
            "voe" in host -> SERVER_VOE
            "ok.ru" in host || "okru" in host -> SERVER_OKRU
            "filemoon" in host || "moonplayer" in host || host.startsWith("byse") -> SERVER_FILEMOON
            "uqload" in host -> SERVER_UQLOAD
            DOOD_HOSTS.any { it in host } -> SERVER_DOOD
            "streamtape" in host || "stape" in host -> SERVER_STREAMTAPE
            "mp4upload" in host -> SERVER_MP4UPLOAD
            "yourupload" in host -> SERVER_YOURUPLOAD
            "burstcloud" in host -> SERVER_BURSTCLOUD
            "fastream" in host -> SERVER_FASTREAM
            "upstream" in host -> SERVER_UPSTREAM
            "streamlare" in host -> SERVER_STREAMLARE
            "vudeo" in host || "vudea" in host -> SERVER_VUDEO
            "mixdrop" in host || "mxdrop" in host -> SERVER_MIXDROP
            "wish" in host -> SERVER_STREAMWISH
            "filelions" in host || "vidhide" in host || "streamhide" in host || "ahvsh" in host -> SERVER_VIDHIDE
            else -> null
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.internalData == lang }
                .thenByDescending { it.hosterName.endsWith(server) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Utilities ==============================

    private suspend inline fun <reified T, reified V : Any> gql(query: String, variables: V): T = client.newCall(graphQLPost(API_URL, apiHeaders, query, variables = variables))
        .awaitSuccess()
        .parseGraphQLAs<T>()

    /** Returns the first two path segments, e.g. `/doramas-online/<slug>?id=<id>` -> (doramas-online, slug). */
    private fun String.pathAndSlug(): Pair<String, String> {
        val segments = (baseUrl + this).toHttpUrl().pathSegments
        val slug = segments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: throw Exception("URL no válida: $this")
        return segments[0] to slug
    }

    private fun displayTitle(name: String, nameEs: String?): String {
        val original = name.trim()
        val spanish = nameEs?.trim()
        return if (spanish.isNullOrEmpty() || spanish.equals(original, ignoreCase = true)) original else "$original ($spanish)"
    }

    private fun imageUrl(posterPath: String?, poster: String?): String? {
        val path = posterPath?.takeIf { it.isNotBlank() } ?: poster?.takeIf { it.isNotBlank() } ?: return null
        return if (path.startsWith("http")) path else "$TMDB_IMAGE_URL$path"
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Idioma preferido"
            entries = LANGUAGE_PREFS
            entryValues = LANGUAGE_PREFS
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Calidad preferida"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Servidor preferido"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val API_URL = "https://user-api.seriesapi.co/graphql"
        private const val TMDB_IMAGE_URL = "https://image.tmdb.org/t/p/w500"
        private const val PAGE_SIZE = 32
        private const val EPISODES_PAGE_SIZE = 100

        private const val PATH_DORAMAS = "doramas-online"
        private const val PATH_MOVIES = "peliculas-online"

        const val TYPE_DORAMAS = "doramas"
        const val TYPE_MOVIES = "peliculas"
        const val TYPE_VARIETIES = "variedades"

        const val SORT_POPULAR = "POPULARITY_DESC"
        const val SORT_RECENT = "CREATEDAT_DESC"

        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val SERVER_VOE = "Voe"
        private const val SERVER_OKRU = "Okru"
        private const val SERVER_FILEMOON = "Filemoon"
        private const val SERVER_UQLOAD = "Uqload"
        private const val SERVER_DOOD = "Doodstream"
        private const val SERVER_STREAMTAPE = "StreamTape"
        private const val SERVER_STREAMWISH = "StreamWish"
        private const val SERVER_VIDHIDE = "VidHide"
        private const val SERVER_MP4UPLOAD = "Mp4Upload"
        private const val SERVER_YOURUPLOAD = "YourUpload"
        private const val SERVER_BURSTCLOUD = "BurstCloud"
        private const val SERVER_FASTREAM = "Fastream"
        private const val SERVER_UPSTREAM = "Upstream"
        private const val SERVER_STREAMLARE = "Streamlare"
        private const val SERVER_VUDEO = "Vudeo"
        private const val SERVER_MIXDROP = "MixDrop"

        private val DOOD_HOSTS = listOf("dood", "do7go", "playmogo", "ds2play", "d0000d", "d000d")

        private val SERVER_LIST = arrayOf(
            SERVER_VOE, SERVER_FILEMOON, SERVER_OKRU, SERVER_UQLOAD, SERVER_STREAMTAPE, SERVER_DOOD,
            SERVER_STREAMWISH, SERVER_VIDHIDE, SERVER_MP4UPLOAD, SERVER_YOURUPLOAD, SERVER_BURSTCLOUD,
            SERVER_FASTREAM, SERVER_UPSTREAM, SERVER_STREAMLARE, SERVER_VUDEO, SERVER_MIXDROP,
        )

        /** Language codes used in the links ("code_flix" in the API's `listLanguages`). */
        private val LANGUAGES = mapOf(
            "36" to "[ENG]",
            "37" to "[CAST]",
            "38" to "[LAT]",
            "192" to "[SUB]",
            "1327" to "[POR]",
            "13109" to "[COR]",
            "13110" to "[JAP]",
            "13111" to "[MAN]",
            "13112" to "[TAI]",
            "13113" to "[FIL]",
            "13114" to "[IND]",
            "343422" to "[VIET]",
        )

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_PREFS = LANGUAGES.values.toTypedArray()

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = SERVER_VOE

        private const val MEDIA_FIELDS = "_id slug name name_es poster_path poster"

        private val PAGINATION_DORAMA_QUERY = $$"""
            query PaginationDorama($sort: SortDorama, $limit: Int, $filter: FilterDoramasInput, $page: Int) {
              paginationDorama(sort: $sort, limit: $limit, filter: $filter, page: $page) {
                pageInfo { hasNextPage }
                items { $$MEDIA_FIELDS }
              }
            }
        """.trimIndent()

        private val PAGINATION_MOVIE_QUERY = $$"""
            query PaginationMovie($sort: SortMovie, $limit: Int, $filter: FilterMoviesInput, $page: Int) {
              paginationMovie(sort: $sort, limit: $limit, filter: $filter, page: $page) {
                pageInfo { hasNextPage }
                items { $$MEDIA_FIELDS }
              }
            }
        """.trimIndent()

        private val SEARCH_QUERY = $$"""
            query SearchAll($input: String!, $page: Int, $perPage: Int) {
              searchFullDoramas(input: $input, page: $page, perPage: $perPage) {
                pageInfo { hasNextPage }
                items { $$MEDIA_FIELDS }
              }
              searchFullMovies(input: $input, page: $page, perPage: $perPage) {
                pageInfo { hasNextPage }
                items { $$MEDIA_FIELDS }
              }
            }
        """.trimIndent()

        private val DORAMA_DETAILS_QUERY = $$"""
            query DetailDoramaSlug($slug: String!) {
              detailDorama(filter: { slug: $slug }) {
                _id name name_es original_name overview poster_path poster isFinish first_air_date
                genres { name } networks { name } cast { name }
                seasons { season_number emision }
              }
            }
        """.trimIndent()

        private val MOVIE_DETAILS_QUERY = $$"""
            query DetailMovieSlug($slug: String!) {
              detailMovie(filter: { slug: $slug }) {
                _id name name_es overview poster_path poster release_date
                genres { name } networks { name } cast { name }
              }
            }
        """.trimIndent()

        private val MOVIE_ID_QUERY = $$"""
            query MovieId($slug: String!) {
              detailMovie(filter: { slug: $slug }) { _id }
            }
        """.trimIndent()

        private val EPISODE_ID_QUERY = $$"""
            query EpisodeId($slug: String!) {
              detailEpisode(filter: { slug: $slug }) { _id }
            }
        """.trimIndent()

        private val EPISODES_QUERY = $$"""
            query EpisodesPagination($page: Int!, $serie_id: ID!, $season_number: Int!, $limit: Int!) {
              paginationEpisode(page: $page, limit: $limit, sort: NUMBER_ASC, filter: { serie_id: $serie_id, season_number: $season_number }) {
                pageInfo { hasNextPage }
                items { slug name name_es episode_number season_number air_date }
              }
            }
        """.trimIndent()

        private const val ANDROID_APP = "com.asiapp.doramasgo"

        private val EPISODE_LINKS_QUERY = $$"""
            query EpisodeLinksOnline($id: ID!) {
              getEpisodeLinks(id: $id, app: "$$ANDROID_APP") { links_online { link lang } }
            }
        """.trimIndent()

        private val MOVIE_LINKS_QUERY = $$"""
            query MovieLinks($id: ID!) {
              getMovieLinks(id: $id, app: "$$ANDROID_APP") { links_online { link lang } }
            }
        """.trimIndent()
    }
}
