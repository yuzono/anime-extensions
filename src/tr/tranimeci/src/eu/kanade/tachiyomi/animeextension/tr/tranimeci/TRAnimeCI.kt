package eu.kanade.tachiyomi.animeextension.tr.tranimeci

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class TRAnimeCI :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    @Volatile
    private var catalogFilters: CatalogFiltersDto? = null

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$baseUrl/")

    // The CDN only answers requests that look like the site's own player.
    private val videoHeaders: Headers
        get() = headersBuilder()
            .set("Origin", baseUrl)
            .set("Sec-Fetch-Dest", "video")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "cross-site")
            .build()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Latest ===============================

    // The newest episodes are a single page.
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/yeni").use { it.asJsoup() }
        return AnimesPage(document.animeList(), false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val link = query.toHttpUrlOrNull()
        if (link != null && link.host == baseUrl.toHttpUrl().host) {
            return AnimesPage(listOf(getAnimeByLink(link)), false)
        }

        val url = "$baseUrl/anime".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            filters.filterIsInstance<UrlFilter>().forEach { it.addTo(this) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()

        val document = client.get(url).use { it.asJsoup() }
        document.extractNextJs<CatalogFiltersDto>()?.let { catalogFilters = it }
        return AnimesPage(
            // A search without results has no list on the page.
            animes = document.animeList(),
            hasNextPage = document.extractNextJs<PaginationDto>()?.hasNextPage ?: false,
        )
    }

    private suspend fun getAnimeByLink(link: HttpUrl): SAnime {
        val slug = link.pathSegments.getOrNull(1)?.takeIf(String::isNotEmpty)
        val animeSlug = when (link.pathSegments.first().takeIf { slug != null }) {
            "anime", "series" -> slug!!
            "video" -> getPlayer("/video/$slug").slug
            else -> throw Exception("Desteklenmeyen bağlantı")
        }
        return getDetails(animePath(animeSlug)).toSAnime(baseUrl).apply { initialized = true }
    }

    private fun Document.animeList(): List<SAnime> = extractNextJs<List<JsonElement>>(::isCardList)
        .orEmpty()
        .mapNotNull { it.cardAnime()?.parseAs<AnimeDto>()?.toSAnime(baseUrl) }
        .distinctBy { it.url }

    private fun isCardList(element: JsonElement): Boolean {
        val anime = (element as? JsonArray)?.firstOrNull()?.cardAnime() ?: return false
        return "id" in anime && "title" in anime && "image" in anime
    }

    // A card is a React element: ["$", type, key, {"anime": {...}}]
    private fun JsonElement.cardAnime(): JsonObject? {
        val props = (this as? JsonArray)?.getOrNull(3) as? JsonObject
        return props?.get("anime") as? JsonObject
    }

    override fun getFilterList(): AnimeFilterList = buildFilterList(catalogFilters)

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = baseUrl + anime.url.replaceFirst("/series/", "/anime/")

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val details = getDetails(anime.url)
        return SAnimeUpdate(
            // The site renamed some slugs, but the entry has to keep its url.
            anime = if (fetchDetails) details.toSAnime(baseUrl).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) details.toEpisodeList() else episodes,
        )
    }

    private suspend fun getDetails(animeUrl: String): DetailsDto {
        val url = baseUrl + animeUrl.replaceFirst("/series/", "/anime/")
        return client.get(url).extractNextJs<DetailsDto> {
            it is JsonObject && "slug" in it && "seasons" in it && "episodes" in it
        } ?: throw Exception("Anime bilgileri bulunamadı")
    }

    // =============================== Videos ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val player = getPlayer(episode.url)
        if (player.activeEpisode.locked) throw Exception("Bu bölüm şimdilik yalnızca VIP üyelere açık")

        val url = "$baseUrl/api/video/episode-data".toHttpUrl().newBuilder()
            .addPathSegment(player.id)
            .addQueryParameter("episode", player.activeEpisode.numberText)
            .addQueryParameter("n", player.sourcesNonce)
            .build()
        val apiHeaders = headersBuilder().set("Referer", getEpisodeUrl(episode)).build()
        val sources = client.get(url, apiHeaders, CacheControl.FORCE_NETWORK).parseAs<EpisodeDataDto>().activeEpisode

        val subtitles = sources.subtitleSources.map { Track(it.url, it.label) }
        // Every quality lists the same file on several servers.
        return sources.videoSources
            .flatMap { source -> source.urls.map { source.quality to it } }
            .groupBy { (_, videoUrl) -> videoUrl.toHttpUrl().host }
            .values
            .mapIndexed { index, files ->
                Hoster(
                    hosterName = "Sunucu ${index + 1}",
                    videoList = files.map { (quality, videoUrl) ->
                        Video(
                            videoUrl = videoUrl,
                            videoTitle = quality,
                            resolution = quality.filter(Char::isDigit).toIntOrNull(),
                            headers = videoHeaders,
                            subtitleTracks = subtitles,
                            initialized = true,
                        )
                    }.sortVideos(),
                )
            }
    }

    // The nonce expires, so never take the page from the cache.
    private suspend fun getPlayer(episodeUrl: String): PlayerDto = client
        .get(baseUrl + episodeUrl, headers, CacheControl.FORCE_NETWORK)
        .extractNextJs<PlayerDto> { it is JsonObject && "sourcesNonce" in it && "activeEpisode" in it }
        ?: throw Exception("Video oynatıcı bulunamadı")

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle == quality }.thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Tercih edilen kalite",
            summary = "%s",
            entries = PREF_QUALITY_VALUES,
            entryValues = PREF_QUALITY_VALUES,
        )
    }

    companion object {
        // The key and default the extension used on its former theme.
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_VALUES = listOf("1080p", "720p", "480p")
    }
}
