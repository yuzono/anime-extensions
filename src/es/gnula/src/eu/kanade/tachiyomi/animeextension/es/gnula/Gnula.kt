package eu.kanade.tachiyomi.animeextension.es.gnula

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidaraextractor.VidaraExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response

@Source
abstract class Gnula :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing("$baseUrl/archives/movies/page/$page", page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing("$baseUrl/archives/movies/releases/page/$page", page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("search")
                .addQueryParameter("q", query.trim())
                .build()
            // The site ignores any page parameter and returns the same results for every page.
            val results = client.get(url).nextData<ListingProps>("results").results
            return AnimesPage(results.toSAnimeList(), false)
        }

        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        return if (genre.isEmpty()) getPopularAnime(page) else getListing("$baseUrl/$genre/page/$page", page)
    }

    private suspend fun getListing(url: String, page: Int): AnimesPage {
        val results = client.get(url).nextData<ListingProps>("results").results
        return AnimesPage(results.toSAnimeList(), page < results.pages)
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val post = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).nextData<PostProps>("post").post
        return SAnimeUpdate(
            anime = if (fetchDetails) post.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) post.toEpisodeList(anime.url) else episodes,
        )
    }

    private fun Post.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = titles.name
        thumbnail_url = images?.poster ?: anime.thumbnail_url
        genre = genres.mapNotNull { it.name }.joinToString().ifEmpty { null }
        author = cast?.directing?.mapNotNull { it.name }?.distinct()?.joinToString()?.ifEmpty { null }
        status = if (anime.url.isMovie()) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildString {
            overview?.takeIf { it.isNotBlank() }?.let { append(it) }
            val extra = listOfNotNull(
                titles.original?.name?.takeIf { it.isNotBlank() && it != titles.name }?.let { "Título original: $it" },
                releaseDate?.take(4)?.takeIf { it.length == 4 }?.let { "Año: $it" },
                cast?.acting?.mapNotNull { it.name }?.distinct()?.take(6)?.joinToString()?.ifEmpty { null }?.let { "Reparto: $it" },
            )
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun Post.toEpisodeList(animeUrl: String): List<SEpisode> {
        if (animeUrl.isMovie()) {
            return listOf(
                SEpisode.create().apply {
                    url = animeUrl
                    name = "Película"
                    episode_number = 1F
                    date_upload = releaseDate.toDate()
                },
            )
        }

        var number = 0F
        return seasons.flatMap { season ->
            season.episodes.map { ep ->
                SEpisode.create().apply {
                    url = "/series/${ep.slug.name}/seasons/${ep.slug.season}/episodes/${ep.slug.episode}"
                    name = "T${ep.slug.season} - E${ep.slug.episode}" + ep.title?.takeIf { it.isNotBlank() }?.let { " - $it" }.orEmpty()
                    episode_number = ++number
                    date_upload = ep.releaseDate.toDate()
                }
            }
        }.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val response = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK)
        val players = if (episode.url.isMovie()) {
            response.nextData<PostProps>("post").post.players
        } else {
            response.nextData<EpisodeProps>("episode").episode.players
        } ?: return emptyList()

        return listOf(
            LANG_LATINO to players.latino,
            LANG_SPANISH to players.spanish,
            LANG_SUB to players.english,
        ).flatMap { (lang, list) ->
            list.mapNotNull { player ->
                val server = Server.fromKey(player.cyberlocker)
                if (player.result.isBlank() || server == Server.NETU) return@mapNotNull null
                Hoster(
                    hosterUrl = player.result,
                    hosterName = "$lang ${server?.label ?: player.cyberlocker}",
                    internalData = player.cyberlocker,
                )
            }
        }
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val vidaraExtractor by lazy { VidaraExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val embedUrl = client.get(hoster.hosterUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
            .selectFirst("script:containsData(var url =)")?.data()
            ?.let { EMBED_URL_REGEX.find(it)?.groupValues?.get(1) }
            ?: return@withContext emptyList()
        val lang = hoster.hosterName.substringBefore(" ")
        val server = Server.fromKey(hoster.internalData) ?: Server.fromEmbedUrl(embedUrl)

        when (server) {
            Server.VOE -> voeExtractor.videosFromUrl(embedUrl, lang)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(embedUrl) { "$lang StreamWish - $it" }
            Server.DOOD -> doodExtractor.videosFromUrl(embedUrl, lang)
            Server.VIDARA -> vidaraExtractor.videosFromUrl(embedUrl) { "$lang Vidara - $it" }
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(embedUrl.toEmbedUrl(), "$lang Filemoon - ")
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(embedUrl) { "$lang VidHide - $it" }
            Server.STREAMTAPE -> streamTapeExtractor.videosFromUrl(embedUrl, "$lang StreamTape")
            Server.NETU -> emptyList()
            null -> universalExtractor.videosFromUrl(embedUrl, headers, prefix = "$lang ")
        }
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(lang) }
                .thenByDescending { it.hosterName.endsWith(" $server", ignoreCase = true) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Seleccionar>", ""),
                Pair("Películas", "archives/movies/releases"),
                Pair("Series", "archives/series/releases"),
                Pair("Acción", "genres/accion"),
                Pair("Animación", "genres/animacion"),
                Pair("Aventura", "genres/aventura"),
                Pair("Ciencia ficción", "genres/ciencia-ficcion"),
                Pair("Comedia", "genres/comedia"),
                Pair("Crimen", "genres/crimen"),
                Pair("Documental", "genres/documental"),
                Pair("Drama", "genres/drama"),
                Pair("Familia", "genres/familia"),
                Pair("Fantasía", "genres/fantasia"),
                Pair("Guerra", "genres/guerra"),
                Pair("Historia", "genres/historia"),
                Pair("Misterio", "genres/misterio"),
                Pair("Música", "genres/musica"),
                Pair("Romance", "genres/romance"),
                Pair("Suspenso", "genres/suspenso"),
                Pair("Terror", "genres/terror"),
                Pair("Western", "genres/western"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    // ============================= Utilities ==============================

    private inline fun <reified T> Response.nextData(key: String): T = extractNextJs<T> { it is JsonObject && key in it }
        ?: throw Exception("No se encontraron datos en la página")

    private fun String.isMovie() = startsWith("/movies/")

    private enum class Server(val label: String, val keys: List<String>, val hosts: List<String>) {
        VOE("Voe", listOf("voesx", "voe"), listOf("voe.sx")),
        STREAMWISH("StreamWish", listOf("streamwish"), listOf("streamwish", "wish")),
        DOOD("Doodstream", listOf("doodstream", "dood"), listOf("dood", "my3cloud")),
        VIDARA("Vidara", listOf("vidara"), listOf("vidara")),
        FILEMOON("Filemoon", listOf("filemoon"), listOf("filemoon", "byse")),
        VIDHIDE("VidHide", listOf("vidhide"), listOf("vidhide", "filelions")),
        STREAMTAPE("StreamTape", listOf("streamtape"), listOf("streamtape")),
        NETU("Netu", listOf("netu"), listOf("hqq.", "netu")),
        ;

        companion object {
            fun fromKey(key: String): Server? = key.lowercase().let { k -> entries.firstOrNull { k in it.keys } }

            fun fromEmbedUrl(url: String): Server? {
                val host = url.toHttpUrlOrNull()?.host ?: return null
                return entries.firstOrNull { server -> server.hosts.any { it in host } }
            }
        }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val LANG_LATINO = "[LAT]"
        private const val LANG_SPANISH = "[CAST]"
        private const val LANG_SUB = "[SUB]"

        private val EMBED_URL_REGEX = Regex("""var url = '([^']+)'""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = Server.entries.filter { it != Server.NETU }.map { it.label }.toTypedArray()

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = LANG_LATINO
        private val LANGUAGE_LIST = arrayOf(LANG_LATINO, LANG_SPANISH, LANG_SUB)
    }
}
