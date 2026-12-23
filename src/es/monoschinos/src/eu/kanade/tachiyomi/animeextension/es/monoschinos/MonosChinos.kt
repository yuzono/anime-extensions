package eu.kanade.tachiyomi.animeextension.es.monoschinos

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class MonosChinos :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/animes?p=$page", headers)
        .use { it.asJsoup().toAnimesPage() }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page == 1) {
            baseUrl.toHttpUrl()
        } else {
            baseUrl.toHttpUrl()
                .newBuilder()
                .addQueryParameter("page", page.toString())
                .build()
        }
        return client.get(url, headers)
            .use { it.asJsoup().toLatestAnimesPage() }
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val params = Filters.getQueryParameters(filters)
        val builder = when {
            query.isNotBlank() -> {
                "$baseUrl/buscar".toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("q", query)
                    .addQueryParameter("p", page.toString())
            }
            params.isNotEmpty() -> {
                "$baseUrl/animes".toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("p", page.toString())
                    .apply {
                        params.forEach { (name, value) ->
                            addQueryParameter(name, value)
                        }
                    }
            }
            else -> {
                "$baseUrl/animes".toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("p", page.toString())
            }
        }
        return client.get(builder.build(), headers)
            .use { it.asJsoup().toAnimesPage() }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime = anime, episodes = episodes)
        }
        val document = client.get("$baseUrl${anime.url}", headers)
            .use { it.asJsoup() }
        val newEpisodes = if (fetchEpisodes) {
            parseEpisodes(document, anime.url)
        } else {
            episodes
        }
        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = newEpisodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1")?.text()?.takeIf { it.isNotEmpty() }
            ?: throw Exception("MonosChinos: missing <h1> title on ${document.location()}")
        thumbnail_url = document.select("img").firstOrNull { img ->
            val src = img.absUrl("src").lowercase()
            src.contains("portada") || src.contains("poster")
        }?.getImageUrl()
            ?: document.selectFirst("img:not([src*='logo'])")?.getImageUrl()
            ?: anime.thumbnail_url
        description = document.selectFirst("h3:contains(Sobre la serie)")?.nextElementSibling()?.text()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("p:contains(Sinopsis completa)")?.nextElementSibling()?.text()
                ?.takeIf { it.isNotEmpty() }
            ?: document.select("p").firstOrNull { it.text().length > 50 }?.text()
                ?.takeIf { it.isNotEmpty() }
            ?: anime.description
        genre = document.select("a[href*='/genero/']").joinToString { it.text() }
            .takeIf { it.isNotEmpty() }
            ?: anime.genre
        val statusText = (
            document.selectFirst("span:contains(Estado)")?.nextElementSibling()?.text()
                ?: document.selectFirst("h3:contains(Estado)")?.nextElementSibling()?.text()
                ?: document.select("span, div").firstOrNull { element ->
                    val text = element.text().lowercase()
                    "estreno" in text || "emis" in text || "finalizado" in text || "cancelado" in text
                }?.text()
                ?: "Desconocido"
            ).lowercase()
        status = parseStatus(statusText)
            .takeIf { it != SAnime.UNKNOWN }
            ?: anime.status
        initialized = true
    }

    private suspend fun parseEpisodes(document: Document, animeUrlPath: String): List<SEpisode> {
        val animeUrl = "$baseUrl$animeUrlPath"
        var ajaxUrl = findEpisodeAjaxUrl(document, animeUrl)
            ?: throw Exception("MonosChinos: could not find episode AJAX URL for $animeUrl")
        val episodeSlug = findEpisodeSlug(document, animeUrl)
            ?: throw Exception("MonosChinos: could not determine episode slug for $animeUrl")
        val episodes = mutableListOf<SEpisode>()
        val seen = mutableSetOf<Float>()
        var page = 1
        while (page <= MAX_EPISODE_PAGES) {
            val requestUrl = ajaxUrl.newBuilder()
                .setQueryParameter("p", page.toString())
                .build()
            val requestHeaders = headers.newBuilder()
                .set("Referer", animeUrl)
                .set("X-Requested-With", "XMLHttpRequest")
                .set("Accept", "application/json, text/javascript, */*; q=0.01")
                .build()

            val json = client.get(requestUrl, requestHeaders)
                .use { response ->
                    response.parseAs<EpisodesDto>()
                }

            json.paginateUrl?.toHttpUrlOrNull()?.let { ajaxUrl = it }
            if (json.eps.isEmpty()) break

            val pageEpisodes = json.eps
                .distinctBy { it.numStr }
                .mapNotNull { dto ->
                    val numStr = dto.numStr.trim()
                    if (numStr.isBlank()) return@mapNotNull null
                    val episodeNumber = numStr.toFloatOrNull() ?: return@mapNotNull null

                    val displayNumber = numStr.removeSuffix(".0")

                    SEpisode.create().apply {
                        name = "Episodio $displayNumber"
                        episode_number = episodeNumber
                        setUrlWithoutDomain("/ver/$episodeSlug-episodio-$displayNumber")
                    }
                }
                .filter { seen.add(it.episode_number) }

            episodes += pageEpisodes
            if (pageEpisodes.isEmpty()) break

            val perpage = json.perpage ?: 0
            // The API may return the whole list ignoring perpage; stop unless the page is full.
            // Key case: One Piece (perpage=50, eps.size=1180).
            if (perpage <= 0 || json.eps.size != perpage) break
            page++
        }
        return episodes.sortedByDescending { it.episode_number }
    }

    private fun findEpisodeAjaxUrl(document: Document, animeUrl: String): HttpUrl? {
        val raw = document.selectFirst("section.caplist")?.attr("data-ajax")
            ?.takeIf { it.isNotBlank() }
            ?: CAPLIST_AJAX_REGEX.find(document.html())?.value
            ?: return null
        return if (raw.startsWith("http", ignoreCase = true)) {
            raw.toHttpUrlOrNull()
        } else {
            animeUrl.toHttpUrl().resolve(raw)
        }
    }

    private fun findEpisodeSlug(document: Document, animeUrl: String): String? = document.selectFirst("a[href^='/ver/']")?.absUrl("href")
        ?.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
        ?.substringBefore("-episodio-")
        ?.takeIf { it.isNotBlank() }
        ?: animeUrl.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
            ?.replace(SUB_ES_REGEX, "")
            ?.takeIf { it.isNotBlank() }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get("$baseUrl${episode.url}", headers)
            .use { it.asJsoup() }
        return document.select("button.play-video[data-player]")
            .mapNotNull { button ->
                val encoded = button.attr("data-player").trim()
                if (encoded.isBlank()) return@mapNotNull null
                val decodedUrl = try {
                    String(Base64.decode(encoded, Base64.DEFAULT))
                } catch (_: Exception) {
                    null
                } ?: return@mapNotNull null

                if (!isSafeHosterUrl(decodedUrl)) return@mapNotNull null

                val serverName = button.attr("data-server").takeIf { it.isNotBlank() }
                    ?: button.text().takeIf { it.isNotBlank() }
                    ?: decodedUrl.toHttpUrlOrNull()!!.host

                Hoster(
                    hosterUrl = decodedUrl,
                    hosterName = serverName,
                    internalData = serverName,
                )
            }
            .distinctBy { it.hosterUrl }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedByDescending { matchesPref(it.hosterName, server) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = serverVideoResolver(
        url = hoster.hosterUrl,
        serverName = hoster.internalData,
    ).distinctBy { it.videoUrl }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareBy<Video>(
                { matchesPref(it.videoTitle, server) },
                { it.videoTitle.contains(quality) },
                { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun getFilterList(): AnimeFilterList = Filters.FILTER_LIST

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
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val mixdropExtractor by lazy { MixDropExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val uqloadExtractor by lazy { UqloadExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    private val conventions = listOf(
        "voe" to listOf(
            "voe",
            "tubelessceliolymph",
            "simpulumlamerop",
            "urochsunloath",
            "nathanfromsubject",
            "yip.",
            "metagnathtuggers",
            "donaldlineelse",
        ),
        "okru" to listOf("ok.ru", "okru"),
        "filemoon" to listOf(
            "filemoon",
            "moonplayer",
            "moviesm4u",
            "files.im",
            "filemoon.sx",
            "bysekoze",
            "bysezoxexe",
        ),
        "uqload" to listOf("uqload", "upload"),
        "mp4upload" to listOf("mp4upload"),
        "streamwish" to listOf(
            "streamwish", "wishembed", "strwish", "wish", "kswplayer", "swhoi",
            "multimovies", "uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg",
        ),
        "doodstream" to listOf(
            "doodstream", "dood.", "ds2play", "doods.", "ds2video", "dooood",
            "d000d", "d0000d", "dooodster", "dvsplayer", "dvsplay", "playmogo",
        ),
        "mixdrop" to listOf("mixdrop", "mxdrop"),
        "streamtape" to listOf("streamtape", "stp", "stape", "shavetape"),
        "lulu" to listOf("lulu", "lulustream", "luluvdo"),
        "mega" to listOf("mega.nz", "mega.co.nz"),
    )

    private val doodstreamDomains = listOf(
        "doodstream.com", "dvsplay.com", "dooodster.com", "dood.to", "dooood.com",
        "doods.pro", "d000d.com", "ds2play.com", "ds2video.com", "d0000d.com",
        "playmogo.com", "dvsplayer.com",
    )

    private var cachedDoodDomain: String? = null

    private suspend fun serverVideoResolver(url: String, serverName: String = ""): List<Video> {
        val source = url.lowercase()
        val serverKey = serverName.lowercase().replace(NON_ALNUM, "")
        val exactMatched = if (serverKey.isEmpty()) {
            null
        } else {
            conventions.firstOrNull { (_, aliases) ->
                aliases.any { alias -> alias.lowercase().replace(NON_ALNUM, "") == serverKey }
            }?.first
        }
        val nameMatched = exactMatched ?: if (serverKey.isEmpty()) {
            null
        } else {
            conventions.firstOrNull { (key, aliases) ->
                val k = key.lowercase()
                serverKey.contains(k) ||
                    k.contains(serverKey) ||
                    aliases.filterNot { it.lowercase() in EXACT_ONLY_ALIASES }
                        .any { serverKey.contains(it.lowercase().replace(NON_ALNUM, "")) }
            }?.first
        }
        val sourceMatched = nameMatched ?: conventions.firstOrNull { (_, aliases) ->
            aliases.filterNot { it.lowercase() in EXACT_ONLY_ALIASES }.any { it in source }
        }?.first
        val effectiveMatched = sourceMatched ?: when {
            serverKey.contains("dood") -> "doodstream"
            serverKey.contains("filemoon") -> "filemoon"
            serverKey.contains("Lulu") -> "lulu"
            serverKey.contains("mxdrop") -> "mixdrop"
            else -> null
        }

        if (effectiveMatched == "doodstream") {
            val candidates = buildDoodCandidates(url)
            for (candidate in candidates) {
                val videos = tryDoodExtract(candidate)
                if (videos.isNotEmpty()) {
                    candidate.toHttpUrlOrNull()?.host?.let { cachedDoodDomain = it }
                    return videos
                }
            }
            return emptyList()
        }

        return when (effectiveMatched) {
            "voe" -> voeExtractor.videosFromUrl(url)
            "okru" -> okruExtractor.videosFromUrl(url)
            "filemoon" -> filemoonExtractor.videosFromUrl(url, prefix = "Filemoon:")
            "uqload" -> uqloadExtractor.videosFromUrl(url)
            "mp4upload" -> mp4uploadExtractor.videosFromUrl(url, headers)
            "streamwish" -> streamwishExtractor.videosFromUrl(url, videoNameGen = { "StreamWish:$it" })
            "mixdrop" -> mixdropExtractor.videosFromUrl(url)
            "streamtape" -> streamTapeExtractor.videosFromUrl(url)
            "lulu" -> luluExtractor.videosFromUrl(url, prefix = "LuluStream:")
            "mega" -> megaExtractor.videosFromUrl(url, prefix = "Mega:")
            else -> if (isSafeHosterUrl(url)) {
                universalExtractor.videosFromUrl(url, headers)
            } else {
                emptyList()
            }
        }
    }

    private fun buildDoodCandidates(url: String): List<String> {
        val original = url.toHttpUrlOrNull() ?: return listOf(url)
        val path = original.encodedPath
        val query = original.encodedQuery
        val originalHost = original.host
        val ordered = buildList {
            add(originalHost)
            cachedDoodDomain?.takeIf { it != originalHost }?.let { add(it) }
            addAll(doodstreamDomains.filter { it != originalHost && it != cachedDoodDomain })
        }
        return ordered.map { host ->
            if (query != null) "https://$host$path?$query" else "https://$host$path"
        }
    }

    private suspend fun tryDoodExtract(url: String): List<Video> = try {
        doodExtractor.videosFromUrl(url, "DoodStream:")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun Document.toAnimesPage(): AnimesPage = AnimesPage(
        select("a[href*='/anime/']")
            .filter { it.selectFirst("h3, h2, .title") != null }
            .map { element ->
                SAnime.create().apply {
                    title = element.selectFirst("h3, h2, .title")!!.text()
                    thumbnail_url = element.selectFirst("img")?.getImageUrl()
                    setUrlWithoutDomain(element.absUrl("href"))
                }
            },
        selectFirst("a[rel='next']") != null,
    )

    private fun Document.toLatestAnimesPage(): AnimesPage {
        val items = select("section:has(h2:contains(Últimos capítulos)) a[href*='/ver/']")
            .filter { it.selectFirst("h3, h2, .title, .card-title") != null }
        val animeList = items.mapNotNull { a ->
            val episodeUrl = a.absUrl("href")
            val episodeSlug = episodeUrl.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
                ?: return@mapNotNull null

            val animeSlugBase = episodeSlug.replace(EPISODE_SLUG_REGEX, "")
            if (animeSlugBase.isBlank()) return@mapNotNull null

            val animeUrl = if (animeSlugBase.endsWith("-sub-espanol")) {
                "/anime/$animeSlugBase"
            } else {
                "/anime/$animeSlugBase-sub-espanol"
            }
            val title = a.selectFirst("h3, h2, .title, .card-title")!!.text()
            val episodeNumber = a.select("span, div")
                .firstOrNull { EP_NUM_REGEX.containsMatchIn(it.text()) }
                ?.text()
                ?.let { EP_NUM_REGEX.find(it)?.groupValues?.get(1) }
                .orEmpty()
            SAnime.create().apply {
                this.title = if (episodeNumber.isNotBlank()) {
                    "$title - Episodio $episodeNumber"
                } else {
                    title
                }
                setUrlWithoutDomain(animeUrl)
                description = a.select("span, div").lastOrNull {
                    it.text().isNotEmpty() && !EP_NUM_REGEX.containsMatchIn(it.text())
                }?.text()
                thumbnail_url = a.selectFirst("img")?.getImageUrl()
            }
        }
        return AnimesPage(animeList, selectFirst("a[rel='next']") != null)
    }

    private fun Element.getImageUrl(): String? {
        val candidates = listOf("data-src", "data-lazy-src", "srcset", "src")
        return candidates.mapNotNull { name ->
            when (name) {
                "srcset" -> this.absUrl("srcset").substringBefore(" ")
                else -> this.absUrl(name)
            }
        }.firstOrNull { url ->
            url.isNotBlank() && !url.contains("anime.png") && !url.contains("logo")
        }
    }

    private fun parseStatus(value: String): Int {
        val status = value.lowercase()
        return when {
            "estreno" in status || "emis" in status || "ongoing" in status -> SAnime.ONGOING
            "finalizado" in status || "finished" in status -> SAnime.COMPLETED
            "cancelado" in status || "cancelled" in status -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
    }

    private fun isSafeHosterUrl(url: String): Boolean = url.toHttpUrlOrNull()?.let { parsed ->
        parsed.scheme == "http" || parsed.scheme == "https"
    } ?: false

    private fun matchesPref(text: String, pref: String): Boolean {
        val t = text.lowercase().replace(NON_ALNUM, "")
        if (t.isEmpty()) return false
        val keys: List<String> = PREF_SERVER_ALIASES[pref] ?: listOf(pref.lowercase())
        return keys.any { key ->
            val k = key.lowercase().replace(NON_ALNUM, "")
            when {
                k.isEmpty() -> false
                k in EXACT_ONLY_ALIASES -> t == k
                else -> t.contains(k) || k.contains(t)
            }
        }
    }

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Filemoon"
        private val SERVER_LIST = arrayOf(
            "Voe", "StreamWish", "Okru", "Uqload", "Filemoon", "DoodStream",
            "MixDrop", "Streamtape", "Mp4Upload", "LuluStream", "Mega",
        )
        private val PREF_SERVER_ALIASES: Map<String, List<String>> = mapOf(
            "Voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
            "StreamWish" to listOf("streamwish", "wish", "swdyu", "iplayerhls", "strwish", "wishembed", "kswplayer", "swhoi", "multimovies", "uqloads", "neko-stream", "streamgg"),
            "Okru" to listOf("okru", "ok.ru"),
            "Uqload" to listOf("uqload"),
            "Filemoon" to listOf("filemoon", "bysekoze", "bysezoxexe", "moonplayer", "files.im", "moviesm4u", "filemoon.sx"),
            "DoodStream" to listOf("doodstream", "dood", "ds2play", "ds2video", "dvsplay", "dvsplayer", "playmogo", "dooood", "d000d", "d0000d", "dooodster", "doods"),
            "MixDrop" to listOf("mixdrop", "mxdrop"),
            "Streamtape" to listOf("streamtape", "stape", "stp", "shavetape"),
            "Mp4Upload" to listOf("mp4upload"),
            "LuluStream" to listOf("lulustream", "lulu", "luluvdo"),
            "Mega" to listOf("mega.nz", "mega.co.nz"),
        )
        private const val MAX_EPISODE_PAGES = 200
        private val CAPLIST_AJAX_REGEX = Regex("""/ajax/caplist/(\d+)""")

        private val EPISODE_SLUG_REGEX = Regex("-episodio-[\\d.]+$")

        private val SUB_ES_REGEX = Regex("-sub-espanol$")
        private val QUALITY_REGEX = Regex("""(\d+)p""")
        private val EP_NUM_REGEX = Regex(
            """(?:ep|episodio|cap|capítulo|chapter)\.?\s*(\d+(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE,
        )
        private val NON_ALNUM = Regex("[^a-z0-9]")
        private val EXACT_ONLY_ALIASES = setOf("upload")
    }
}
