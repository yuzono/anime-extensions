package eu.kanade.tachiyomi.animeextension.es.pandrama

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vkextractor.VkExtractor
import aniyomi.lib.youtubeextractor.YoutubeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Pandrama :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder().set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getListing(page, mapOf("sort" to "popular"))

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getListing(page, mapOf("sort" to "updated"))

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) return getListing(page, mapOf("s" to query.trim()), path = "")

        val params = filters.filterIsInstance<QueryFilter>().associate { it.param to it.value }
        return getListing(page, params)
    }

    override fun getFilterList(): AnimeFilterList = getPandramaFilters()

    private suspend fun getListing(page: Int, params: Map<String, String>, path: String = "explorar/"): AnimesPage {
        val url = "$baseUrl/$path".toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            params.forEach { (name, value) -> if (value.isNotEmpty()) addQueryParameter(name, value) }
        }.build()
        val document = client.get(url).useAsJsoup()
        return AnimesPage(
            animes = document.select("ul.pc-grid > li.pc-card").map { it.toSAnime() },
            hasNextPage = document.selectFirst(".pc-pages a.next") != null,
        )
    }

    private fun Element.toSAnime(): SAnime {
        val link = selectFirst("a.hl-item-thumb")!!
        return SAnime.create().apply {
            setUrlWithoutDomain(link.absUrl("href"))
            title = link.attr("title")
            thumbnail_url = link.absUrl("data-original")
        }
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        if (anime.isFromOldSite()) throw Exception(OLD_SITE_MESSAGE)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toSAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) document.toEpisodeList() else episodes,
        )
    }

    // Entries saved from pandrama.com, whose pages don't exist on the new site
    private fun SAnime.isFromOldSite() = url.startsWith("/detalle/")

    private fun Document.toSAnimeDetails(anime: SAnime) = SAnime.create().apply {
        url = anime.url
        title = selectFirst("h1.pc-w__title")!!.text()
        thumbnail_url = selectFirst(".pc-wp__thumb img")?.absUrl("src") ?: anime.thumbnail_url
        genre = select(".pc-wp__tags a").eachText().joinToString().ifEmpty { null }
        status = when (selectFirst(".pc-wp__intro .dpx-badge")?.text()) {
            "En emisión" -> SAnime.ONGOING
            "Finalizada" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        val info = select("#details .dpx-details > div").associate {
            it.selectFirst("dt")?.text().orEmpty() to it.selectFirst("dd")?.text().orEmpty()
        }
        author = info["Dirección"] ?: info["Creador"]
        artist = select("#cast .dpx-person__name").eachText().take(6).joinToString().ifEmpty { null }
        description = listOf(
            select("#details .dpx-clamp p").eachText().joinToString("\n\n"),
            DETAILS.mapNotNull { label -> info[label]?.let { "$label: $it" } }.joinToString("\n"),
        ).filter(String::isNotEmpty).joinToString("\n\n").ifEmpty { null }
    }

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        if (anime.isFromOldSite()) return emptyList()
        val animes = client.get(getAnimeUrl(anime)).useAsJsoup().select("#related article.dpx-card").map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(card.selectFirst("a.dpx-card__link")!!.absUrl("href"))
                title = card.selectFirst(".dpx-card__title")!!.text()
                thumbnail_url = card.selectFirst("img")?.absUrl("src")
            }
        }
        return if (animes.isEmpty()) emptyList() else listOf(Related("También te puede gustar", animes))
    }

    // ============================== Episodes ==============================

    private fun Document.toEpisodeList(): List<SEpisode> {
        val title = selectFirst("h1.pc-w__title")?.text()
        val seasons = select(".pc-epg__panel")
        return seasons.flatMap { season ->
            val prefix = if (seasons.size > 1) "T${season.attr("data-pc-season-panel")} - " else ""
            season.select("a.pc-epg__tile").map { it.toSEpisode(prefix, title) }
        }.reversed()
    }

    private fun Element.toSEpisode(prefix: String, seriesTitle: String?) = SEpisode.create().apply {
        setUrlWithoutDomain(absUrl("href"))
        // A "Nuevo" badge can follow the number
        val number = selectFirst("span")!!.text()
        // The title is "Episodio 1 · <name>", where unnamed episodes repeat the number or the series' title
        val episodeName = attr("title").substringAfter(" · ", "")
        name = buildString {
            append(prefix, "Episodio ", number)
            val isUnnamed = episodeName.isBlank() || episodeName == seriesTitle || UNNAMED_EPISODE_REGEX.matches(episodeName)
            if (!isUnnamed) append(" - ", episodeName)
        }
        episode_number = number.toFloatOrNull() ?: -1F
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // Episodes saved from pandrama.com hold a JSON list of its player pages
        if (episode.url.startsWith("[")) throw Exception(OLD_SITE_MESSAGE)
        val episodeUrl = getEpisodeUrl(episode)
        val names = mutableMapOf<String, Int>()
        return client.get(episodeUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
            .select("li.dooplay_player_option")
            .mapNotNull { option ->
                val server = Server.fromHost(option.selectFirst(".server")?.text().orEmpty()) ?: return@mapNotNull null
                val language = when (option.closest("[data-lang-panel]")?.attr("data-lang-panel")) {
                    "mx" -> LANG_LATINO
                    "es" -> LANG_CASTELLANO
                    else -> LANG_SUBTITLED
                }
                val name = "$language - ${server.label}"
                val count = names.merge(name, 1, Int::plus)!!
                Hoster(
                    hosterName = if (count > 1) "$name $count" else name,
                    internalData = PlayerData(
                        post = option.attr("data-post"),
                        nume = option.attr("data-nume"),
                        type = option.attr("data-type"),
                        episodeUrl = episodeUrl,
                    ).toJsonString(),
                )
            }
    }

    private suspend fun getEmbedUrl(data: PlayerData): String {
        val ajaxHeaders = headers.newBuilder()
            .set("Referer", data.episodeUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", data.post)
            .add("nume", data.nume)
            .add("type", data.type)
            .build()
        return client.post("$baseUrl/wp-admin/admin-ajax.php", ajaxHeaders, body).parseAs<PlayerDto>().embedUrl
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val youtubeExtractor by lazy { YoutubeExtractor(client, headers) }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val embedUrl = getEmbedUrl(hoster.internalData.parseAs())
        // The site wraps some players in a page of its own, with the real one in `source`
        val url = embedUrl.toHttpUrl().queryParameter("source") ?: embedUrl
        when (Server.fromHost(url.toHttpUrl().host)) {
            Server.BYSE -> filemoonExtractor.videosFromUrl(url, "Byse - ")
            Server.OKRU -> okruExtractor.videosFromUrl(url)
            Server.VK -> vkExtractor.videosFromUrl(url, "Vk - ")
            Server.LULU -> luluExtractor.videosFromUrl(url, "")
            Server.VIDHIDE -> vidHideExtractor.videosFromUrl(url)
            Server.ABYSS -> abyssExtractor.videosFromUrl(url)
            Server.DAILYMOTION -> dailymotionExtractor.videosFromUrl(url)
            Server.YOUTUBE -> youtubeExtractor.videosFromUrl(url)
            Server.DIRECT -> playlistUtils.extractFromHls(url, videoNameGen = { "Directo - $it" })
            null -> emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { server in it.hosterName },
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { "${quality}p" in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private enum class Server(val label: String, private vararg val hosts: String) {
        BYSE("Byse", "byse", "filemoon"),
        VK("Vk", "vk.com", "vkvideo.ru"),
        OKRU("Okru", "ok.ru"),
        LULU("Lulu", "lulu"),
        VIDHIDE("VidHide", "morencius", "vidhide"),
        ABYSS("Abyss", "abyss"),
        DAILYMOTION("Dailymotion", "dailymotion.com"),
        YOUTUBE("YouTube", "youtube.com"),
        DIRECT("Directo", "mydramawave.com", "crazymaplestudios.com", "ondemandkorea.com"),
        ;

        companion object {
            fun fromHost(host: String): Server? = entries.firstOrNull { server -> server.hosts.any { it in host } }
        }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(PREF_LANG_KEY, "Preferred language", LANGUAGES, PREF_LANG_DEFAULT)
        screen.addListPreference(PREF_SERVER_KEY, "Preferred server", SERVERS, PREF_SERVER_DEFAULT)
        screen.addListPreference(PREF_QUALITY_KEY, "Preferred quality", QUALITIES, PREF_QUALITY_DEFAULT)
    }

    private fun PreferenceScreen.addListPreference(key: String, title: String, values: Array<String>, default: String) {
        ListPreference(context).apply {
            this.key = key
            this.title = title
            entries = values
            entryValues = values
            setDefaultValue(default)
            summary = "%s"
        }.also(::addPreference)
    }

    companion object {
        private const val OLD_SITE_MESSAGE = "Pandrama cambió de sitio. Busca este título de nuevo y migra la entrada"

        private val DETAILS = listOf("Título original", "Canal", "Estudio", "País", "Días de emisión")

        private val UNNAMED_EPISODE_REGEX = Regex("""Episod(?:io|e) \d+""")
        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private const val LANG_LATINO = "Latino"
        private const val LANG_CASTELLANO = "Castellano"
        private const val LANG_SUBTITLED = "Subtitulado"

        private const val PREF_LANG_KEY = "preferred_language"
        private const val PREF_LANG_DEFAULT = LANG_LATINO
        private val LANGUAGES = arrayOf(LANG_LATINO, LANG_CASTELLANO, LANG_SUBTITLED)

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_DEFAULT = Server.BYSE.label
        private val SERVERS = Server.entries.map { it.label }.toTypedArray()

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITIES = arrayOf("1080", "720", "480", "360")
    }
}
