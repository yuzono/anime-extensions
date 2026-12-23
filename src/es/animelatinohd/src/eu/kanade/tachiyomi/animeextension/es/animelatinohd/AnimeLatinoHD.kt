package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class AnimeLatinoHD :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val home = client.get("$baseUrl/").useAsJsoup().extractNextJs<HomeDto> { element ->
            element is JsonObject && (element["episodes"] as? JsonArray)?.firstOrNull()?.let { it is JsonObject && "anime_slug" in it } == true
        } ?: error("No se encontraron episodios recientes")
        val animes = home.episodes.distinctBy { it.animeSlug }.map { it.toSAnime() }
        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        val language = filters.firstInstanceOrNull<LanguageFilter>()?.toUriPart().orEmpty()
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            // The language listings take no search or filter parameters.
            if (search.isEmpty() && language.isNotEmpty()) {
                addPathSegment(language)
            } else {
                addPathSegment("directorio")
                if (search.isNotEmpty()) addQueryParameter("search", search)
                filters.firstInstanceOrNull<TypeFilter>()?.addTo(this, "type")
                filters.firstInstanceOrNull<StatusFilter>()?.addTo(this, "status")
                filters.firstInstanceOrNull<YearFilter>()?.addTo(this, "year")
                filters.firstInstanceOrNull<GenreFilter>()?.addTo(this, "genre")
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return directoryPage(url)
    }

    private suspend fun directoryPage(url: HttpUrl): AnimesPage {
        val directory = client.get(url).useAsJsoup().extractNextJs<DirectoryDto>()
            ?: error("No se encontró el listado de animes")
        return AnimesPage(directory.data.map { it.toSAnime() }, directory.currentPage < directory.lastPage)
    }

    private fun UriPartFilter.addTo(builder: HttpUrl.Builder, name: String) {
        toUriPart().takeIf(String::isNotEmpty)?.let { builder.addQueryParameter(name, it) }
    }

    override fun getFilterList() = getAnimeLatinoHDFilters()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val page = animePage(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) page.anime.toSAnime().apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) page.episodes.map { it.toSEpisode(page.anime.slug) } else episodes,
        )
    }

    private suspend fun animePage(anime: SAnime): AnimePageDto = client.get(baseUrl + anime.url).useAsJsoup().extractNextJs<AnimePageDto>()
        ?: error("No se encontraron los datos del anime")

    private fun AnimeDto.toSAnime() = SAnime.create().apply {
        title = name
        thumbnail_url = poster?.let { "$IMAGE_URL/w600_and_h900_bestv2$it" }
        genre = genres?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)
            ?.joinToString { slug -> GENRE_NAMES[slug] ?: slug.replace('-', ' ').replaceFirstChar(Char::titlecase) }
            ?.ifEmpty { null }
        this.status = when (this@toSAnime.status) {
            0 -> SAnime.COMPLETED
            1 -> SAnime.ONGOING
            2 -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
        if (type == "Movie" && this@toSAnime.status == 0) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            overview?.takeIf(String::isNotBlank)?.let(::append)
            val extras = listOfNotNull(
                nameAlternative?.takeIf(String::isNotBlank)?.let { "Nombres alternativos: $it" },
                type?.let { "Tipo: ${TYPE_NAMES[it] ?: it}" },
                (premiered ?: aired)?.takeIf(String::isNotBlank)?.let { "Estreno: $it" },
                rating?.takeIf(String::isNotBlank)?.let { "Clasificación: $it" },
                voteAverage?.let { "Puntuación: ${"%.1f".format(Locale.ROOT, it)}" },
            )
            if (extras.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extras.joinToString("\n"))
            }
        }.ifEmpty { null }
        initialized = true
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val relations = animePage(anime).relations ?: return emptyList()
        return listOf(
            "Precuela" to relations.prequel,
            "Secuela" to relations.sequel,
            "Relacionados" to relations.related,
        ).filter { it.second.isNotEmpty() }
            .map { (name, animes) -> Related(name, animes.map { it.toSAnime() }) }
    }

    // ============================== Episodes ==============================
    private fun EpisodeDto.toSEpisode(slug: String) = SEpisode.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "/ver/$slug/$numberText"
        name = "Episodio $numberText"
        episode_number = number
        date_upload = dateFormat.tryParse(createdAt?.take(19))
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val players = client.get(baseUrl + episode.url).useAsJsoup().extractNextJs<EpisodePageDto>()?.players
            ?: error("No se encontraron los servidores")
        return players.map { player ->
            val server = SERVER_NAMES[player.serverName.lowercase()] ?: player.serverName
            Hoster(hosterUrl = player.bridgeUrl, hosterName = "[${player.language}] $server")
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { it.hosterName.endsWith(" $server") },
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val embedUrl = client.get(hoster.hosterUrl, bridgeHeaders).useAsJsoup()
            .selectFirst("iframe[src]")?.absUrl("src")
            ?: return emptyList()
        val host = embedUrl.toHttpUrlOrNull()?.host ?: return emptyList()
        val server = hostServer(host) ?: hoster.hosterName.substringAfter("] ")
        return withContext(Dispatchers.IO) {
            when (server) {
                "Filemoon" -> filemoonExtractor.videosFromUrl(embedUrl, headers = headers)
                "Lulu" -> luluExtractor.videosFromUrl(embedUrl, "")
                "VOE" -> voeExtractor.videosFromUrl(embedUrl)
                else -> emptyList()
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private val bridgeHeaders get() = headers.newBuilder().set("Referer", "$baseUrl/").build()

    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    private fun hostServer(host: String) = when {
        "filemoon" in host || "byse" in host -> "Filemoon"
        "lulu" in host -> "Lulu"
        "voe" in host -> "VOE"
        else -> null
    }

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Idioma preferido",
            summary = "%s",
            entries = LANGUAGE_NAMES,
            entryValues = LANGUAGE_VALUES,
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private val GENRE_NAMES = GENRES.associate { (name, slug) -> slug to name }

        private val TYPE_NAMES = mapOf(
            "TV" to "Serie",
            "Movie" to "Película",
            "Special" to "Especial",
            "OVA" to "OVA",
            "ONA" to "ONA",
        )

        // The site names its players after Greek letters, each always backed by the same host.
        private val SERVER_NAMES = mapOf(
            "delta" to "Filemoon",
            "epsilon" to "Lulu",
            "gamma" to "VOE",
        )

        private val SERVERS = listOf("Filemoon", "Lulu", "VOE")
        private val QUALITIES = listOf("1080", "720", "480", "360")
        private val LANGUAGE_NAMES = listOf("Latino", "Subtitulado", "Castellano")
        private val LANGUAGE_VALUES = listOf("[LAT]", "[SUB]", "[ESP]")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private const val PREF_SERVER_KEY = "preferred_hoster"
        private const val PREF_SERVER_DEFAULT = "Filemoon"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
