package eu.kanade.tachiyomi.animeextension.en.anisnatch

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.flixcloudextractor.FlixCloudExtractor
import aniyomi.lib.flixcloudextractor.FlixCloudStreamInterceptor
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
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.JSON_MEDIA_TYPE
import keiyoushi.utils.addListPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

    private val flixCloudStream = FlixCloudStreamInterceptor { headers }

    override val streamInterceptors: List<StreamInterceptor> = listOf(flixCloudStream)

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
            apiLock.withLock { if (this.cipher === cipher) this.cipher = null }
            return api(endpoint, request, retry = false)
        }
        val status = json.parseAs<StatusDto>()
        if (!status.success) {
            if (retry && !request.token.isNullOrEmpty() && status.message.orEmpty().contains("expired", ignoreCase = true)) {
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
        animeFromUrl(query)?.let { return AnimesPage(listOf(it), false) }
        if (query.isNotBlank()) {
            return api<AnimePageResponse>("api/search", ApiRequest(keyword = query.trim(), page = page)).toAnimesPage(page)
        }
        val params = filters.filterIsInstance<QueryFilter>()
            .filter { it.value.isNotEmpty() }
            .joinToString("&") { "${it.key}=${it.value}" }
        return filter(params.ifEmpty { "sort=default" }, page)
    }

    /** A link to a title or one of its episodes, as opened from the site. */
    private suspend fun animeFromUrl(query: String): SAnime? {
        val url = query.trim().toHttpUrlOrNull() ?: return null
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        val id = segments.getOrNull(1)?.toIntOrNull()
            ?.takeIf { segments.first() == "anime" || segments.first() == "watch" }
            ?: throw Exception("Unsupported url")
        val anime = SAnime.create().apply { this.url = id.toString() }
        return fetchDetails(anime)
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

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/anime/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (id, number) = episode.url.split('|')
        return "$baseUrl/watch/$id?ep=$number"
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime.url.toInt()) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime = api<AnimeResponse>("api/anime", ApiRequest(id = anime.url.toInt())).data.anime.toSAnime(anime)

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
            if (!titleEn.isNullOrBlank() && titleEn != this@toSAnime.title) append("Romaji: ${this@toSAnime.title}\n")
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
                    "Sub".takeIf { dto.hasSub },
                    "Dub".takeIf { dto.hasDub },
                    "Filler".takeIf { dto.isFiller },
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
            val label = AUDIO_LABELS[audio] ?: audio.uppercase()
            list.map { server ->
                Hoster(
                    hosterUrl = "$baseUrl/video/${server.source}",
                    hosterName = "${server.title} ($label)",
                    internalData = "$id|$number|${server.source}",
                )
            }
        }.distinctBy { it.internalData }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val audio = preferredAudio
        return sortedByDescending { it.hosterName.endsWith(audio) }
    }

    private val preferredAudio get() = "(${AUDIO_LABELS[preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT)!!]})"

    /**
     * The player page runs a browser check before it shows the player, so it is loaded in a
     * WebView; the player it then shows is read here.
     */
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val (id, number, source) = hoster.internalData.split('|', limit = 3)
        val playerUrl = "$baseUrl/video/$source-$PLAYER_PROXIES-$PLAYER_LANG"
        val html = playerResolver.playerHtml("$baseUrl/watch/$id?ep=$number", playerUrl, token(), id.toInt())
        val videos = playerExtractor.videosFromPlayer(html, playerUrl, baseUrl, hoster.hosterName).sortVideos()
        // Without a preferred video the app waits for every server before it plays
        if (!hoster.hosterName.endsWith(preferredAudio)) return videos
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return videos.mapIndexed { index, video ->
            if (index == 0 && (video.resolution?.toString() == quality || video.videoTitle.contains(quality))) video.copy(preferred = true) else video
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        flixCloudExtractor.videoThumbnails(video)?.let { return it }
        val vttUrl = video.internalData.toHttpUrlOrNull() ?: return null
        return VideoThumbnails.fromVtt(client.get(vttUrl, video.headers ?: headers))
    }

    private val playerResolver by lazy { PlayerResolver(headers["User-Agent"]) }

    private val flixCloudExtractor by lazy { FlixCloudExtractor(client, headers, flixCloudStream, preferences) }

    private val playerExtractor by lazy { PlayerExtractor(client, headers, flixCloudExtractor) }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = PREF_AUDIO_DEFAULT,
            title = "Preferred audio",
            summary = "%s",
            entries = AUDIO_LABELS.values.toList(),
            entryValues = AUDIO_LABELS.keys.toList(),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private val TOKEN_REGEX = Regex("""<meta name="token" content="([^"]+)">""")
        private val CONFIG_TOKEN_REGEX = Regex("""configToken\s*=\s*'([^']+)'""")
        private val VERSION_REGEX = Regex("""version\s*=\s*'([^']+)'""")
        private val SERVER_TIME_REGEX = Regex("""serverTime\s*=\s*(\d+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        // Unset fields are left out of the body
        private val REQUEST_JSON = Json {
            encodeDefaults = false
            explicitNulls = false
        }

        // The site's player url ends with its stream proxies and subtitle language
        private const val PLAYER_PROXIES = "3~5~2~1~4"
        private const val PLAYER_LANG = "en"

        private val AUDIO_LABELS = mapOf("sub" to "Sub", "soft-sub" to "Soft Sub", "dub" to "Dub")

        private const val PREF_AUDIO_KEY = "pref_audio_type"
        private const val PREF_AUDIO_DEFAULT = "sub"

        private val QUALITIES = listOf("1080", "720", "480", "360")
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
