package eu.kanade.tachiyomi.animeextension.en.anisnatch

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.universalextractor.UniversalExtractor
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
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.JSON_MEDIA_TYPE
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AniSnatch :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // ================================= Api ================================

    private val apiLock = Mutex()
    private var cipher: SnatchCipher? = null
    private var sessionToken: String? = null

    /** The home page carries the cipher's alphabet and marker, xor'd with values next to it. */
    private suspend fun cipher(): SnatchCipher = apiLock.withLock {
        cipher ?: run {
            val html = client.get("$baseUrl/", cacheControl = CacheControl.FORCE_NETWORK).bodyString()
            fun find(regex: Regex) = regex.find(html)?.groupValues?.get(1) ?: throw Exception("Could not read the site's api keys")
            val key = (find(TOKEN_REGEX) + find(VERSION_REGEX) + find(SERVER_TIME_REGEX)).toByteArray()
            val encrypted = Base64.decode(find(CONFIG_TOKEN_REGEX), Base64.DEFAULT)
            val config = String(ByteArray(encrypted.size) { i -> (encrypted[i].toInt() xor key[i % key.size].toInt()).toByte() })
                .parseAs<ConfigDto>()
            SnatchCipher(config.key, ByteArray(config.mark.size) { config.mark[it].toByte() }).also { cipher = it }
        }
    }

    private suspend fun token(): String = sessionToken ?: api<InitResponse>("api/init", ApiRequest(token = "")).token.also { sessionToken = it }

    private suspend inline fun <reified T> api(endpoint: String, request: ApiRequest): T = api(endpoint, request, retry = true).parseAs()

    private suspend fun api(endpoint: String, request: ApiRequest, retry: Boolean): String {
        val cipher = cipher()
        val payload = cipher.encode(request.toJsonString(REQUEST_JSON))
        val body = client.post(
            "$baseUrl/$endpoint/${SnatchCipher.now()}",
            headers,
            payload.body.toRequestBody(JSON_MEDIA_TYPE),
        ).use { it.body.bytes() }
        val json = cipher.decode(body, payload.authenticator)
        if (json == null) {
            // The site rotates its keys: fetch them again
            if (!retry) throw Exception("Could not decode the site's answer")
            apiLock.withLock { this.cipher = null }
            return api(endpoint, request, retry = false)
        }
        val status = json.parseAs<StatusDto>()
        if (!status.success) {
            if (retry && request.token != null && status.message.orEmpty().contains("expired", ignoreCase = true)) {
                sessionToken = null
                return api(endpoint, request.copyWithToken(token()), retry = false)
            }
            throw Exception(status.message?.ifBlank { null } ?: "The site refused the request")
        }
        return json
    }

    private fun ApiRequest.copyWithToken(token: String) = ApiRequest(id, ep, page, keyword, query, token)

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = filter("sort=popularity", page)

    override suspend fun getLatestUpdates(page: Int) = filter("sort=recently", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            return api<AnimePageResponse>("api/search", ApiRequest(keyword = query.trim(), page = page)).toAnimesPage(page)
        }
        val params = filters.filterIsInstance<QueryFilter>()
            .filter { it.value.isNotEmpty() }
            .joinToString("&") { "${it.key}=${it.value}" }
        return filter(params.ifEmpty { "sort=default" }, page)
    }

    /** The filter query goes as unpadded base64, reversed. */
    private suspend fun filter(params: String, page: Int): AnimesPage {
        val query = Base64.encodeToString(params.toByteArray(), Base64.NO_WRAP).trimEnd('=').reversed()
        return api<AnimePageResponse>("api/filter", ApiRequest(query = query, page = page)).toAnimesPage(page)
    }

    private fun AnimePageResponse.toAnimesPage(page: Int) = AnimesPage(data?.anime.orEmpty().map { it.toSAnime() }, page < totalPages)

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the filters"),
        SortFilter(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
        RatedFilter(),
        LanguageFilter(),
    )

    // =============================== Details ==============================

    // The site is a single-page app without links to its titles
    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/"

    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val id = anime.url.toInt()
        return SAnimeUpdate(
            anime = if (fetchDetails) api<AnimeResponse>("api/anime", ApiRequest(id = id)).data.anime.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(id) else episodes,
        )
    }

    private fun AnimeDetailsDto.toSAnime(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = titleEn?.ifBlank { null } ?: this@toSAnime.title
        thumbnail_url = picture ?: anime.thumbnail_url
        genre = info?.genres?.joinToString()?.ifEmpty { null }
        author = info?.studios?.joinToString()?.ifEmpty { null }
        status = when (this@toSAnime.status?.lowercase()) {
            "currently airing" -> SAnime.ONGOING
            "finished airing" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        description = buildString {
            info?.synopsis?.trim()?.let { append(it).append("\n\n") }
            if (titleEn != null && titleEn != this@toSAnime.title) append("Romaji: ${this@toSAnime.title}\n")
            info?.type?.let { append("Type: $it\n") }
            info?.aired?.let { append("Aired: $it\n") }
            info?.season?.let { append("Season: $it\n") }
            info?.source?.let { append("Source: $it\n") }
            info?.duration?.let { append("Duration: $it\n") }
            info?.rating?.let { append("Rating: $it\n") }
            info?.score?.takeIf { it > 0 }?.let { append("Score: $it\n") }
        }.trim().ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(id: Int): List<SEpisode> {
        // SimpleDateFormat isn't thread-safe, and updates can run concurrently
        val dateFormat = SimpleDateFormat("MMM dd, yyyy", Locale.ENGLISH)
        return api<EpisodesResponse>("api/loadEPs", ApiRequest(id = id, token = token())).episodes.map { dto ->
            val number = dto.number.toInt()
            SEpisode.create().apply {
                url = "$id|$number"
                episode_number = dto.number
                name = "Episode $number" + dto.title?.ifBlank { null }?.let { ": $it" }.orEmpty()
                date_upload = dateFormat.tryParse(dto.airDate)
                scanlator = listOfNotNull(
                    "Sub".takeIf { dto.sub == true },
                    "Dub".takeIf { dto.dub == true },
                    "Filler".takeIf { dto.filler == true },
                ).joinToString().ifEmpty { null }
                summary = dto.description?.trim()?.ifEmpty { null }
                preview_url = dto.image
            }
        }
            .distinctBy { it.url }
            .sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (id, number) = episode.url.split('|').map { it.toInt() }
        val servers = api<ServersResponse>("api/loadSVs", ApiRequest(id = id, ep = number, token = token())).server
        return servers.flatMap { (audio, list) ->
            val label = audio.uppercase()
            list.map { Hoster(hosterUrl = "$baseUrl/video/${it.source}", hosterName = "${it.title} ($label)", internalData = it.source) }
        }.distinctBy { it.internalData }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val audio = "(${preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT)!!})"
        return sortedByDescending { it.hosterName.endsWith(audio) }
    }

    /**
     * The player page runs a browser check before it loads the stream, so it is opened in a
     * WebView, which runs the site's own check, and the stream it requests is picked up.
     */
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        universalExtractor.videosFromUrl(hoster.hosterUrl, headers, prefix = hoster.hosterName)
    }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = PREF_AUDIO_DEFAULT,
            title = "Preferred audio",
            summary = "%s",
            entries = listOf("Sub", "Dub", "Soft sub"),
            entryValues = listOf("SUB", "DUB", "SOFT-SUB"),
        )
    }

    companion object {
        private val TOKEN_REGEX = Regex("""<meta name="token" content="([^"]+)">""")
        private val CONFIG_TOKEN_REGEX = Regex("""configToken\s*=\s*'([^']+)'""")
        private val VERSION_REGEX = Regex("""version\s*=\s*'([^']+)'""")
        private val SERVER_TIME_REGEX = Regex("""serverTime\s*=\s*(\d+)""")

        // Unset fields are left out of the body
        private val REQUEST_JSON = Json {
            encodeDefaults = false
            explicitNulls = false
        }

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "SUB"
    }
}
