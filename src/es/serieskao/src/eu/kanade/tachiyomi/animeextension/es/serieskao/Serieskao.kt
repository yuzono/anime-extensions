package eu.kanade.tachiyomi.animeextension.es.serieskao

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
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
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.select.Elements
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Serieskao :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(POPULAR_PATH, page)

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(LATEST_PATH, page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getListing(filters.toPath() ?: POPULAR_PATH, page)

        val url = "$baseUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .build()
        return getListing(url, page)
    }

    override fun getFilterList(): AnimeFilterList = getSeriesKaoFilters()

    private suspend fun getListing(path: String, page: Int): AnimesPage = getListing("$baseUrl/$path".toHttpUrl(), page)

    private suspend fun getListing(url: HttpUrl, page: Int): AnimesPage {
        val pageUrl = url.newBuilder().addQueryParameter("page", page.toString()).build()
        val document = client.get(pageUrl).useAsJsoup()
        return AnimesPage(
            animes = document.select("article.card").toSAnimeList(),
            hasNextPage = document.selectFirst(".pagination a[aria-label=Siguiente]") != null,
        )
    }

    private fun Elements.toSAnimeList(): List<SAnime> = mapNotNull { card ->
        val link = card.selectFirst("a.card__link[href]") ?: return@mapNotNull null
        SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = card.selectFirst(".card__title")!!.text()
            thumbnail_url = card.selectFirst("img")?.absUrl("src")?.toLargePoster()
            update_strategy = updateStrategy(url)
        }
    }

    private fun String.toLargePoster() = replace(POSTER_SIZE_REGEX, "/t/p/w500/")

    private fun isMovie(url: String) = url.startsWith("/pelicula/")

    private fun updateStrategy(url: String) = if (isMovie(url)) AnimeUpdateStrategy.ONLY_FETCH_ONCE else AnimeUpdateStrategy.ALWAYS_UPDATE

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnime(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodeList(anime.url) else episodes,
        )
    }

    private fun Document.toSAnime(anime: SAnime) = SAnime.create().apply {
        val info = select(".detail-meta__row").associate { row ->
            // Alternative titles are tags with nothing between them.
            val tags = row.select(".detail-meta__tag").eachText()
            row.selectFirst(".detail-meta__label")?.text().orEmpty().removeSuffix(":") to
                tags.joinToString().ifEmpty { row.selectFirst(".detail-meta__value")?.text().orEmpty() }
        }

        url = anime.url
        title = selectFirst(".detail-hero__title")!!.text()
        thumbnail_url = selectFirst(".detail-hero__poster img")?.absUrl("src")?.toLargePoster() ?: anime.thumbnail_url
        genre = select(".detail-hero__genre").eachText().joinToString().ifEmpty { null }
        author = info["Director"]
        artist = info["Reparto"]
        // The site doesn't say whether a series has ended.
        status = if (isMovie(url)) SAnime.COMPLETED else SAnime.UNKNOWN
        update_strategy = updateStrategy(url)
        description = buildString {
            selectFirst(".detail-hero__desc")?.wholeText()?.trim()?.let(::append)

            val extra = listOfNotNull(
                selectFirst(".detail-hero__year")?.text(),
                selectFirst(".detail-hero__rating")?.text()?.ifEmpty { null }?.let { "Puntuación: $it" },
            ) + info.filterKeys { it !in HIDDEN_INFO }.map { (label, value) -> "$label: $value" }
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animes = client.get(baseUrl + anime.url).useAsJsoup().select("article.card").toSAnimeList()
        return if (animes.isEmpty()) emptyList() else listOf(Related("Títulos relacionados", animes))
    }

    // ============================== Episodes ==============================

    private fun Document.toEpisodeList(animeUrl: String): List<SEpisode> {
        if (isMovie(animeUrl)) {
            return listOf(
                SEpisode.create().apply {
                    url = animeUrl
                    name = "Película"
                    episode_number = 1F
                },
            )
        }

        return select(".episodes-list a[data-season][data-episode]").map { element ->
            val season = element.attr("data-season")
            val number = element.attr("data-episode")
            val episodeTitle = element.selectFirst(".episode-item__title")?.text().orEmpty()
            SEpisode.create().apply {
                // The fragment makes the site open this episode; fetchHosterList reads it too.
                url = "$animeUrl#s$season-e$number"
                name = buildString {
                    append("T$season - Episodio $number")
                    if (episodeTitle.isNotEmpty() && !GENERIC_TITLE_REGEX.matches(episodeTitle)) append(": $episodeTitle")
                }
                episode_number = number.toFloat()
            }
        }.distinctBy { it.url }.reversed() // Some pages list an episode twice.
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val urls = getServersDocument(episode).select(".server-btn[data-url]")
            .mapNotNull { it.absUrl("data-url").toHttpUrlOrNull() }
            .distinct() // Two buttons can open the same player.

        // A player that fails must not hide the other servers, so its error only counts when nothing else is left.
        var error: Exception? = null
        val hosters = urls.flatMap { url ->
            try {
                getHosters(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e
                emptyList()
            }
        }
        if (hosters.isEmpty()) error?.let { throw it }

        return hosters.sortHosters().mapIndexed { index, hoster ->
            if (index > 0) return@mapIndexed hoster
            Hoster(hosterUrl = hoster.hosterUrl, hosterName = hoster.hosterName, internalData = hoster.internalData + FIRST_CHOICE)
        }
    }

    private suspend fun getHosters(url: HttpUrl): List<Hoster> = when (url.pathSegments.first()) {
        "vidurl" -> getPlayerHosters(url)

        // This page only redirects to Uqload, and it is blocked by Cloudflare.
        "uqlink.php" -> listOfNotNull(url.queryParameter("id")?.let { Server.UQLOAD.toHoster("https://uqload.is/embed-$it.html") })

        else -> listOfNotNull(Server.find(url)?.toHoster(url.toString()))
    }

    /** Movies list their servers on their own page, episodes get theirs from the API. */
    private suspend fun getServersDocument(episode: SEpisode): Document {
        val path = episode.url.substringBefore("#")
        if (isMovie(path)) return client.get(baseUrl + path).useAsJsoup()

        val (season, number) = EPISODE_URL_REGEX.find(episode.url)?.destructured
            ?: throw Exception("Actualiza la lista de episodios")
        val html = client.get("$baseUrl/api/episodio$path/$season/$number", CacheControl.FORCE_NETWORK).parseAs<EpisodeDto>().html
        return Jsoup.parseBodyFragment(html, baseUrl)
    }

    /** The player has two versions: encrypted links in a script, or a plain list of servers. */
    private suspend fun getPlayerHosters(playerUrl: HttpUrl): List<Hoster> {
        val document = client.get(playerUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val script = document.selectFirst("script:containsData(let dataLink)")?.data()
            ?: return document.getPlainHosters()

        val files = (script.substringAfter("let dataLink =").substringBefore("];") + "]").parseAs<List<PlayerFileDto>>()
        val key by lazy {
            val (challenge, salt) = listOf(CHALLENGE_REGEX, SALT_REGEX).map { it.find(script)!!.groupValues[1] }
            MessageDigest.getInstance("SHA-256").digest((challenge + salt).toByteArray())
        }
        return files.flatMap { file ->
            file.embeds.mapNotNull { embed ->
                val link = embed.link ?: return@mapNotNull null
                val url = (if (link.startsWith("http")) link else decryptOrNull(link, key))?.trim()?.toHttpUrlOrNull()
                    ?: return@mapNotNull null
                Server.find(url, embed.server)?.toHoster(url.toString(), file.language)
            }
        }
    }

    private fun Document.getPlainHosters(): List<Hoster> {
        val languages = select(".SelectLangDisp li[data-lang]").associate { element ->
            // The code is only in the flag's file name: .../lang/LAT.png
            element.attr("data-lang") to element.selectFirst("img")?.attr("src").orEmpty().substringAfterLast("/").substringBefore(".")
        }
        return select(".OptionsLangDisp li[data-url]:not([data-download])").mapNotNull { element ->
            val url = element.attr("data-url").toHttpUrlOrNull() ?: return@mapNotNull null
            Server.find(url, element.selectFirst("span")?.text().orEmpty())
                ?.toHoster(url.toString(), languages[element.attr("data-lang")].orEmpty())
        }
    }

    /** The first 16 bytes of the link are its IV. Null if this one link is broken, so the others still show. */
    private fun decryptOrNull(link: String, key: ByteArray): String? = runCatching {
        val data = Base64.decode(link, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(data, 0, IV_SIZE))
        cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE).decodeToString()
    }.getOrNull()

    private fun Server.toHoster(url: String, languageCode: String = "") = Hoster(
        hosterUrl = url,
        hosterName = listOfNotNull(LANGUAGES[languageCode.uppercase()], label).joinToString(" "),
        internalData = name,
    )

    // The app waits for every server before it picks a video, so one that doesn't answer mustn't take the default 30 seconds.
    private val hosterClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val voeExtractor by lazy { VoeExtractor(hosterClient, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(hosterClient, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(hosterClient, headers) }
    private val doodExtractor by lazy { DoodExtractor(hosterClient) }
    private val uqloadExtractor by lazy { UqloadExtractor(hosterClient) }
    private val filemoonExtractor by lazy { FilemoonExtractor(hosterClient) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl
        val videos = when (Server.valueOf(hoster.internalData.removeSuffix(FIRST_CHOICE))) {
            Server.VOE -> voeExtractor.videosFromUrl(url)
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url)
            Server.STREAMWISH -> streamWishExtractor.videosFromUrl(url)
            Server.DOODSTREAM -> doodExtractor.videosFromUrl(url)
            Server.UQLOAD -> uqloadExtractor.videosFromUrl(url)
            Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.replace("/d/", "/e/"))
        }
        // The app plays a preferred video at once, without waiting for the other servers.
        if (hoster.internalData.endsWith(FIRST_CHOICE)) {
            videos.sortVideos().mapIndexed { index, video -> video.copy(preferred = index == 0) }
        } else {
            videos
        }
    }

    /**
     * VidHide's newer player serves fMP4 HLS with separate audio, which the app's FFmpeg can't resume
     * after a seek, so it is played as DASH.
     */
    override suspend fun fetchResolvedVideo(video: Video): Video? {
        val audioUrl = video.audioTracks.firstOrNull()?.url
        if (video.initialized || audioUrl == null) return video
        val videoHeaders = video.headers ?: headers
        if ("#EXT-X-MAP:" !in client.get(video.videoUrl, videoHeaders).bodyString()) return video
        return video.copy(
            videoUrl = HlsDashServer.register(client, videoHeaders, video.videoUrl, audioUrl),
            audioTracks = emptyList(),
            initialized = true,
        )
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { it.hosterName.endsWith(server) },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            // mpv can't seek in VOE's HLS streams, so its MP4 copies go first whatever their quality.
            compareByDescending<Video> { it.videoTitle.startsWith("VOE:MP4") }
                .thenByDescending { it.videoTitle.contains("${quality}p") }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private enum class Server(val label: String, private vararg val keywords: String) {
        VOE("Voe", "voe"),
        VIDHIDE("VidHide", "vidhide", "morencius"),
        STREAMWISH("StreamWish", "wish", "hglink", "hgcloud"),
        DOODSTREAM("Doodstream", "dood"),
        UQLOAD("Uqload", "uqload"),
        FILEMOON("Filemoon", "filemoon", "byse"),
        ;

        companion object {
            /** The host decides, as the site's own name for a server can be wrong. */
            fun find(url: HttpUrl, name: String = ""): Server? = entries.firstOrNull { it.matches(url.host) }
                ?: entries.firstOrNull { it.matches(name) }
        }

        private fun matches(value: String) = keywords.any { value.contains(it, ignoreCase = true) }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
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
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val POPULAR_PATH = "series/populares"
        private const val LATEST_PATH = "series"

        private const val IV_SIZE = 16

        /** Marks the first server of the list in [Hoster.internalData]. */
        private const val FIRST_CHOICE = "#first"

        private val HIDDEN_INFO = setOf("", "Director", "Reparto", "Tráiler")

        // JAP and KOR are the original audio with Spanish subtitles.
        private val LANGUAGES = mapOf(
            "LAT" to "[LAT]",
            "ESP" to "[CAST]",
            "SUB" to "[SUB]",
            "VOSE" to "[SUB]",
            "JAP" to "[SUB]",
            "KOR" to "[SUB]",
        )

        private val POSTER_SIZE_REGEX = Regex("""/t/p/w\d+/""")
        private val GENERIC_TITLE_REGEX = Regex("""(?:Episodio|Episode|Capítulo) \d+""", RegexOption.IGNORE_CASE)
        private val EPISODE_URL_REGEX = Regex("""#s(\d+)-e(\d+)$""")
        private val CHALLENGE_REGEX = Regex("""LINK_CHALLENGE\s*=\s*'([^']+)'""")
        private val SALT_REGEX = Regex("""LINK_SALT\s*=\s*'([^']+)'""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("[LAT]", "[SUB]", "[CAST]")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "VidHide" // VOE may ask for a human check first.
        private val SERVER_LIST = Server.entries.map { it.label }.toTypedArray()
    }
}
