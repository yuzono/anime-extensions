package eu.kanade.tachiyomi.animeextension.hi.watchanimeworld

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

@Source
abstract class WatchAnimeWorld : AnimeStream() {

    // The theme's /anime archive is a 404 here; the same listing is served at /?post_type=anime
    override val fetchFilters = false

    // PlaylistUtils makes a video of any response, error pages included, so its responses are checked here
    private val playlistUtils by lazy {
        val playlistClient = client.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val isPlaylist = try {
                response.isSuccessful &&
                    response.peekBody(PLAYLIST_PEEK_BYTES).string().trimStart().startsWith("#EXTM3U")
            } catch (e: IOException) {
                response.close()
                throw e
            }
            if (!isPlaylist) {
                response.close()
                throw IOException("Not an HLS playlist (HTTP ${response.code}): ${chain.request().url}")
            }
            response
        }.build()
        PlaylistUtils(playlistClient, headers)
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }

    private val metadataFetcher by lazy { EpisodeMetadataFetcher(client) }

    // ============================== Popular ===============================

    override fun popularAnimeUrl(page: Int) = animeListUrl(page, "popular")

    // =============================== Latest ===============================

    override fun latestUpdatesUrl(page: Int) = animeListUrl(page, "update")

    private fun animeListUrl(page: Int, order: String) = baseUrl.toHttpUrl().newBuilder()
        .addQueryParameter("post_type", "anime")
        .addQueryParameter("order", order)
        .addQueryParameter("page", page.toString())
        .build()
        .toString()

    // =============================== Search ===============================

    // An episode link opens its series, found through the episode page's "All Episodes" link
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host == baseUrl.toHttpUrl().host && EPISODE_PATH_REGEX.containsMatchIn(url.encodedPath)) {
            val series = client.get(url).useAsJsoup().selectFirst("div.nvsc a[href]")?.absUrl("href")
            if (!series.isNullOrEmpty()) return super.getSearchAnime(page, series, filters)
        }
        return super.getSearchAnime(page, query, filters)
    }

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        if (query.isNotEmpty()) return textSearchUrl(page, query)

        // The language archives take no other filter
        filters.firstInstanceOrNull<LanguageFilter>()?.toUriPart()?.takeIf(String::isNotEmpty)?.let {
            return "$baseUrl/language/$it/page/$page/"
        }

        return baseUrl.toHttpUrl().newBuilder().apply {
            addQueryParameter("post_type", "anime")
            filters.firstInstanceOrNull<GenresFilter>()?.selected?.forEach { addQueryParameter("genre[]", it) }
            filters.forEach { filter ->
                if (filter is QueryFilter) filter.toUriPart().takeIf(String::isNotEmpty)?.let { addQueryParameter(filter.param, it) }
            }
            addQueryParameter("page", page.toString())
        }.build().toString()
    }

    override fun getFilterList() = getWatchAnimeWorldFilters()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val update = super.fetchAnimeUpdate(anime, episodes, fetchDetails, fetchEpisodes)
        if (!fetchEpisodes || !preferences.getBoolean(PREF_EPISODE_METADATA_KEY, PREF_EPISODE_METADATA_DEFAULT)) return update
        return SAnimeUpdate(update.anime, addEpisodeMetadata(update.anime.title, update.episodes))
    }

    // ============================== Related ===============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = client.get(getAnimeUrl(anime)).useAsJsoup()
        val recommended = document.select("div.bixbox:has(h3:contains(Recommended)) div.listupd article a.tip")
            .map(::searchAnimeFromElement)
        return if (recommended.isEmpty()) emptyList() else listOf(Related("Recommended", recommended))
    }

    // ============================== Episodes ==============================

    // The site lists episodes in no particular order
    override fun episodeListParse(document: Document): List<SEpisode> = super.episodeListParse(document)
        .sortedWith(compareByDescending<SEpisode> { it.season }.thenByDescending { it.episode_number })

    // Episodes are numbered "<season>x<episode>", movies "1"
    override fun getEpisodeNumber(epNum: String) = epNum.substringAfter('x').toFloatOrNull() ?: 0F

    override fun getEpisodeName(element: Element, epNum: String): String {
        // Some titles are only "<show> Season 15 Episode 348"
        val title = element.selectFirst(".epl-title")?.text().orEmpty().takeUnless(PLACEHOLDER_TITLE_REGEX::containsMatchIn).orEmpty()
        val number = epNum.split('x').let { if (it.size == 2) "S${it[0]} E${it[1]}" else "$episodePrefix $epNum" }
        return if (title.isEmpty()) number else "$number - $title"
    }

    private val SEpisode.season get() = SEASON_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    /**
     * Adds thumbnails and summaries, and titles the site lacks, from AniList, Kitsu and the like.
     * Some shows number every season from 1 and others continue the first season's numbering;
     * the former are looked up season by season, the latter as one anime (key 0).
     */
    private suspend fun addEpisodeMetadata(title: String, episodes: List<SEpisode>): List<SEpisode> {
        val lookups = episodes.groupBy { it.season }.mapValues { (season, seasonEpisodes) ->
            if (season > 1 && seasonEpisodes.minOf { it.episode_number } <= 1F) season else 0
        }
        val metadata = lookups.values.distinct().parallelCatchingMapNotNull { season ->
            season to if (season == 0) metadataFetcher.fetch(null, title) else metadataFetcher.fetchMedia(title, season)
        }.toMap()

        episodes.forEach { episode ->
            val meta = metadata[lookups[episode.season]]?.get(episode.episode_number.toInt()) ?: return@forEach
            meta.thumbnailUrl?.let { episode.preview_url = it }
            meta.description?.let { episode.summary = it }
            if (" - " !in episode.name) meta.title?.takeIf(String::isNotBlank)?.let { episode.name += " - $it" }
        }
        return episodes
    }

    // ============================ Video Links =============================

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val httpUrl = url.toHttpUrl()
        val siteHost = baseUrl.toHttpUrl().host
        val prefix = "$name - "
        return when {
            httpUrl.host == NEKOMUX_DOMAIN || httpUrl.host.endsWith(".$NEKOMUX_DOMAIN") -> nekomuxVideos(url, prefix)
            httpUrl.host != siteHost -> if (AbyssExtractor.isAbyssHost(httpUrl.host)) abyssExtractor.videosFromUrl(url) else emptyList()
            httpUrl.encodedPath.startsWith("/wp-json/zpp/") -> zppVideos(url, siteHost, prefix)
            httpUrl.encodedPath.endsWith("/abyss-multilang.php") -> abyssVideos(httpUrl.queryParameter("data")?.replace(' ', '+'))
            else -> emptyList()
        }
    }

    // The player's source endpoint returns a multi-audio HLS playlist
    private suspend fun nekomuxVideos(url: String, prefix: String): List<Video> {
        val playerUrl = url.substringBefore('?').trimEnd('/')
        val origin = "https://${url.toHttpUrl().host}/"
        val sourceHeaders = headers.newBuilder()
            .set("Referer", playerUrl)
            .set("Accept", "application/json")
            .build()
        val source = client.get("$playerUrl/source", sourceHeaders).parseAs<NekomuxSource>()
        val playlist = source.url?.takeIf { source.ok } ?: return emptyList()
        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(playlist, referer = origin, videoNameGen = { "${prefix}Multi-Audio - $it" })
        }
    }

    // The site's own player, whose playlist endpoint answers with an error text when the video is gone
    private suspend fun zppVideos(url: String, siteHost: String, prefix: String): List<Video> {
        val playerHeaders = headers.newBuilder().set("Referer", url).build()
        val player = client.get(url, playerHeaders).bodyString()
        val playlist = ZPP_SOURCE_REGEX.find(player)?.groupValues?.get(1)?.replace("\\/", "/")
            ?.takeIf { it.toHttpUrlOrNull()?.host == siteHost }
            ?: return emptyList()
        return withContext(Dispatchers.IO) {
            playlistUtils.extractFromHls(playlist, referer = url, videoNameGen = { "$prefix$it" })
        }
    }

    // The site's Abyss page takes a base64 JSON list of one Abyss video per audio language
    // (unencoded in the url, so a "+" in it comes back from queryParameter as a space)
    private suspend fun abyssVideos(data: String?): List<Video> {
        val links = data?.let { Base64.decode(it, Base64.DEFAULT).toString(Charsets.UTF_8).parseAs<List<AbyssLink>>() }.orEmpty()
        return links.parallelCatchingFlatMap { link ->
            val embed = when {
                !link.link.startsWith("http") -> "https://$ABYSS_PLAYER_HOST/?v=${link.link}"
                link.link.toHttpUrlOrNull()?.host?.let(AbyssExtractor::isAbyssHost) == true -> link.link
                else -> return@parallelCatchingFlatMap emptyList()
            }
            abyssExtractor.videosFromUrl(embed, link.language?.let { "$it - " }.orEmpty())
        }
    }

    // Abyss has one video per audio language; the preferred one comes first, then Nekomux, whose
    // single video carries every language as an audio track, then the theme's quality order
    override fun List<Video>.sortVideos(): List<Video> {
        val language = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT)!!
        val quality = preferences.videoSortPref
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.startsWith("$language - ") }
                .thenByDescending { it.videoTitle.contains("Multi-Audio") }
                .thenByDescending { it.videoTitle.contains(quality, true) },
        )
    }

    @Serializable
    private class AbyssLink(val language: String? = null, val link: String)

    @Serializable
    private class NekomuxSource(val ok: Boolean = false, val url: String? = null)

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen)
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = PREF_AUDIO_DEFAULT,
            title = "Preferred audio language",
            summary = "%s",
            entries = AUDIO_LANGUAGES,
            entryValues = AUDIO_LANGUAGES,
        )
        screen.addSwitchPreference(
            key = PREF_EPISODE_METADATA_KEY,
            default = PREF_EPISODE_METADATA_DEFAULT,
            title = "Episode thumbnails and summaries",
            summary = "Look up episode thumbnails, summaries and missing titles on AniList, Kitsu and similar sites",
        )
    }

    private companion object {
        val SEASON_REGEX = Regex("""^S(\d+) E""")
        val ZPP_SOURCE_REGEX = Regex("""SRC\s*=\s*"([^"]+)"""")
        val EPISODE_PATH_REGEX = Regex("""-episode-\d+/?$""")
        val PLACEHOLDER_TITLE_REGEX = Regex("""(?i)\bepisode\s*\d+$""")

        const val ABYSS_PLAYER_HOST = "player.abyssplayer.com"
        const val NEKOMUX_DOMAIN = "nekomux.com"
        const val PLAYLIST_PEEK_BYTES = 1024L
        const val PREF_AUDIO_KEY = "pref_audio_language"
        const val PREF_AUDIO_DEFAULT = "Hindi"
        val AUDIO_LANGUAGES = listOf("Hindi", "Tamil", "Telugu", "Bengali", "Malayalam", "Kannada", "Marathi", "English", "Japanese")

        const val PREF_EPISODE_METADATA_KEY = "pref_episode_metadata"
        const val PREF_EPISODE_METADATA_DEFAULT = true
    }
}
