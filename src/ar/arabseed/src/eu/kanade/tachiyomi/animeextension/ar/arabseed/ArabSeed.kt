package eu.kanade.tachiyomi.animeextension.ar.arabseed

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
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
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class ArabSeed :
    AniSource(),
    ConfigurableAnimeSource {

    // TODO: Check frequency of url changes to potentially
    // add back overridable baseurl preference

    override val supportsLatest = false

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    private val preferences by getPreferencesLazy()

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }

    // ============================== Popular ===============================
    // The movies page lists every movie category at once, with no further pages
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val animes = client.get("$baseUrl/movies/").useAsJsoup().parseAnimes()
        return AnimesPage(animes, false)
    }

    private fun Document.parseAnimes(): List<SAnime> = select(ANIME_SELECTOR).map(::animeFromElement).distinctBy { it.url }

    private fun animeFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        title = element.attr("title").ifEmpty { element.selectFirst("h3")!!.text() }
        thumbnail_url = element.selectFirst("div.post__image img")?.let { img ->
            img.absUrl("data-src").ifEmpty { img.absUrl("src") }
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val path = if (page > 1) "find/page/$page/" else "find/"
            val url = "$baseUrl/$path".toHttpUrl().newBuilder()
                .addQueryParameter("word", query)
                .build()
            val animes = client.get(url).useAsJsoup().parseAnimes()
            // Search pages have no pagination links: a page past the last one is empty
            return AnimesPage(animes, animes.isNotEmpty())
        }

        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val category = filterList.firstInstance<TypeFilter>().toUriPart()
        if (category.isEmpty()) throw Exception("اختر فلتر")

        val url = "$baseUrl/category/$category" + if (page > 1) "page/$page/" else ""
        val document = client.get(url).useAsJsoup()
        return AnimesPage(document.parseAnimes(), document.selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) {
                animeDetailsParse(document).apply {
                    url = anime.url
                    thumbnail_url = thumbnail_url ?: anime.thumbnail_url
                }
            } else {
                anime
            },
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        // Series pages have no poster
        thumbnail_url = document.selectFirst("img.poster-img")?.absUrl("src")?.ifEmpty { null }
        title = document.selectFirst("h1.post__name")!!
            .text()
            .replace(TRANSLATED_SUFFIX_REGEX, "").replace("فيلم ", "")
        genre = document.select("ul.info__area__ul > li:has(div.title__kit:contains(نوع العرض)) ul.tags__list a")
            .eachText().joinToString().ifEmpty { null }
        description = document.selectFirst("div.post__story")?.text()
        // Series are listed by their episodes' pages, which carry the season's episode list
        status = when {
            document.location().contains("/selary/") -> SAnime.UNKNOWN
            document.selectFirst(EPISODE_SELECTOR) != null -> SAnime.UNKNOWN
            else -> SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================
    private suspend fun episodeListParse(document: Document): List<SEpisode> {
        val episodes = document.select(EPISODE_SELECTOR).map(::episodeFromElement)
        if (episodes.isEmpty()) {
            return SEpisode.create().apply {
                setUrlWithoutDomain(document.location())
                name = "مشاهدة"
            }.let(::listOf)
        }
        // Long seasons show their first episodes only, with a button that loads the rest
        val seasonId = document.selectFirst("div.load__more__episodes[data-id]")?.attr("data-id")
            ?: return episodes.reversed()
        return (episodes + moreEpisodes(document, seasonId, episodes.size)).distinctBy { it.url }.reversed()
    }

    private suspend fun moreEpisodes(document: Document, seasonId: String, offset: Int): List<SEpisode> {
        val csrfToken = CSRF_TOKEN_REGEX.find(document.html())?.groupValues?.get(1) ?: return emptyList()
        val ajaxHeaders = headers.newBuilder()
            .set("Referer", document.location())
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val episodes = mutableListOf<SEpisode>()
        repeat(MAX_EPISODE_PAGES) {
            val body = FormBody.Builder()
                .add("season_id", seasonId)
                .add("offset", (offset + episodes.size).toString())
                .add("csrf_token", csrfToken)
                .build()
            val response = client.post("$baseUrl/season__episodes/", ajaxHeaders, body).parseAs<SeasonEpisodesResponse>()
            val page = Jsoup.parseBodyFragment(response.html, baseUrl).select("li a[href]").map(::episodeFromElement)
            episodes += page
            if (!response.hasmore || page.isEmpty()) return episodes
        }
        return episodes
    }

    private fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        name = element.text()
        episode_number = element.selectFirst("div.epi__num b")?.text()?.toFloatOrNull() ?: 0F
    }

    // ============================ Video Links =============================
    // Each server has an embed per quality, fetched from the site in fetchVideoList
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(baseUrl + episode.url, CacheControl.FORCE_NETWORK).useAsJsoup()
        val watchUrl = document.selectFirst("a.watch__btn")!!.absUrl("href")
        val watchDocument = client.get(watchUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val csrfToken = CSRF_TOKEN_REGEX.find(watchDocument.html())!!.groupValues[1]
        val servers = watchDocument.select(SERVER_SELECTOR)
        val qualities = watchDocument.select("ul.qualities__list li[data-quality]").eachAttr("data-quality")
            .ifEmpty { servers.eachAttr("data-qu").distinct() }
        return servers.mapNotNull { element ->
            val link = element.absUrl("data-link")
            // Servers no extractor supports used to yield no videos, so leave them out
            if (serverOf(embedUrlOf(link)) == null) return@mapNotNull null
            Hoster(
                hosterUrl = link,
                hosterName = element.attr("data-server-name").ifEmpty { element.text() },
                internalData = ServerData(
                    watchUrl = watchUrl,
                    postId = element.attr("data-post"),
                    server = element.attr("data-server"),
                    csrfToken = csrfToken,
                    qualities = qualities,
                ).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<ServerData>()
        val ajaxHeaders = headers.newBuilder()
            .set("Referer", data.watchUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        return data.qualities.parallelCatchingFlatMap { quality ->
            val body = FormBody.Builder()
                .add("post_id", data.postId)
                .add("quality", quality)
                .add("server", data.server)
                .add("csrf_token", data.csrfToken)
                .build()
            val response = client.post("$baseUrl/get__watch__server/", ajaxHeaders, body).parseAs<WatchServerResponse>()
            val url = response.server?.takeIf { response.type == "success" }
                ?.let { baseUrl.toHttpUrl().resolve(it)?.toString() }
                ?: return@parallelCatchingFlatMap emptyList()
            videosFromUrl(url, "${quality}p")
        }
    }

    private val filemoonHeaders by lazy {
        headers.newBuilder()
            .set("X-Embed-Origin", baseUrl.toHttpUrl().host)
            .build()
    }

    // The extractors here block; parallelCatchingFlatMap runs this on the IO dispatcher
    private suspend fun videosFromUrl(url: String, quality: String): List<Video> = when (serverOf(url)) {
        Server.DIRECT -> directVideos(url, quality)
        Server.DOOD -> doodExtractor.videosFromUrl(url, quality)
        Server.STREAMWISH -> streamwishExtractor.videosFromUrl(url) { "StreamWish - $quality $it" }
        Server.VOE -> voeExtractor.videosFromUrl(url, "$quality ")
        Server.FILEMOON -> filemoonExtractor.videosFromUrl(url.toEmbedUrl(), "Filemoon $quality - ", filemoonHeaders, "$baseUrl/")
        null -> emptyList()
    }

    // The site's own server: a page that frames a player with a plain <source>
    private suspend fun directVideos(url: String, quality: String): List<Video> {
        val pageHeaders = headers.newBuilder().set("Referer", "$baseUrl/").build()
        var document = client.get(url, pageHeaders).useAsJsoup()
        if (document.selectFirst("source[src]") == null) {
            val frameUrl = document.selectFirst("iframe[src]")?.absUrl("src")?.ifEmpty { null } ?: return emptyList()
            document = client.get(frameUrl, pageHeaders).useAsJsoup()
        }
        val videoUrl = document.selectFirst("source[src]")?.absUrl("src")?.ifEmpty { null } ?: return emptyList()
        val playerUrl = document.location().toHttpUrl()
        val videoHeaders = headers.newBuilder()
            .set("Referer", "${playerUrl.scheme}://${playerUrl.host}/")
            .build()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "MySeed - $quality", headers = videoHeaders))
    }

    // External servers are linked through the site's /vid/?id=<base64 embed url> page
    private fun embedUrlOf(link: String): String {
        val id = link.toHttpUrlOrNull()?.takeIf { "vid" in it.pathSegments }?.queryParameter("id") ?: return link
        return runCatching { String(Base64.decode(id, Base64.DEFAULT)) }.getOrDefault(link)
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    private enum class Server { DIRECT, DOOD, STREAMWISH, VOE, FILEMOON }

    private fun serverOf(url: String): Server? = when {
        "/vids.php" in url || "reviewtech" in url || "reviewrate" in url -> Server.DIRECT
        "dood" in url -> Server.DOOD
        "fviplions" in url || "wish" in url -> Server.STREAMWISH
        "voe.sx" in url -> Server.VOE
        "byse" in url || "filemoon" in url -> Server.FILEMOON
        else -> null
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("الفلترات مش هتشتغل لو بتبحث او وهي فاضيه"),
        TypeFilter(),
    )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class TypeFilter :
        UriPartFilter(
            "نوع الفلم",
            arrayOf(
                Pair("أختر", ""),
                Pair("افلام عربي", "arabic-movies/"),
                Pair("افلام اجنبى", "foreign-movies/"),
                Pair("افلام اسيوية", "asian-movies/"),
                Pair("افلام هندى", "indian-movies/"),
                Pair("افلام تركية", "turkish-movies/"),
                Pair("افلام انيميشن", "animation-movies/"),
                Pair("افلام كلاسيكيه", "%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d9%83%d9%84%d8%a7%d8%b3%d9%8a%d9%83%d9%8a%d9%87/"),
                Pair("افلام مدبلجة", "dubbed-movies/"),
                Pair("افلام Netfilx", "netflix/netflix-movies/"),
                Pair("مسلسلات عربي", "arabic-series/"),
                Pair("مسلسلات اجنبي", "foreign-series/"),
                Pair("مسلسلات تركيه", "turkish-series/"),
                Pair("برامج تلفزيونية", "%d8%a8%d8%b1%d8%a7%d9%85%d8%ac-%d8%aa%d9%84%d9%81%d8%b2%d9%8a%d9%88%d9%86%d9%8a%d8%a9/"),
                Pair("مسلسلات كرتون", "cartoon-series/"),
                Pair("مسلسلات رمضان 2019", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2019/"),
                Pair("مسلسلات رمضان 2020", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2020-hd/"),
                Pair("مسلسلات رمضان 2021", "%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b1%d9%85%d8%b6%d8%a7%d9%86-2021/"),
                Pair("مسلسلات Netfilx", "netflix/netflix-series/"),
            ),
        )

    // =============================== Preferences ===============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)
    }

    // ============================= Utilities ==============================
    companion object {
        private const val ANIME_SELECTOR = "a.movie__block"
        private const val NEXT_PAGE_SELECTOR = ".page-numbers a.next"
        private const val EPISODE_SELECTOR = "ul.episodes__list li a"
        private const val SERVER_SELECTOR = "div.servers__list li[data-link]"

        private const val MAX_EPISODE_PAGES = 100

        private val TRANSLATED_SUFFIX_REGEX = Regex("""\s+مترجمة?$""")
        private val CSRF_TOKEN_REGEX = Regex("""csrf__token['"]?\s*:\s*['"]([^'"]+)""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES by lazy {
            PREF_QUALITY_ENTRIES.map { it.substringBefore("p") }.toTypedArray()
        }
    }
}
