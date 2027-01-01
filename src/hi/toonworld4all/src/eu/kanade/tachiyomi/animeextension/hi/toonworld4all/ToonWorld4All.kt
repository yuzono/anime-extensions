package eu.kanade.tachiyomi.animeextension.hi.toonworld4all

import aniyomi.lib.gdflixextractor.GdFlixExtractor
import aniyomi.lib.hubcloudextractor.HubCloudExtractor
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
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Posts link one archive page per episode. Its files point at `/redirect/<token>` pages that send
 * visitors through link shorteners; the token itself is the AES-CTR encrypted target link.
 */
@Source
abstract class ToonWorld4All : AniSource() {

    override val supportsLatest = false

    // =============================== Catalog ==============================

    override suspend fun getPopularAnime(page: Int) = listing("$baseUrl/page/$page/")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull().isNullOrEmpty()) throw Exception("Unsupported url")
            val anime = SAnime.create().apply { this.url = "/${url.pathSegments.first()}/" }
            return AnimesPage(listOf(fetchAnimeUpdate(anime, emptyList(), fetchDetails = true, fetchEpisodes = false).anime), false)
        }
        if (query.isNotBlank()) {
            return listing("$baseUrl/page/$page/".toHttpUrl().newBuilder().addQueryParameter("s", query.trim()).build().toString())
        }
        val category = CATEGORIES[filters.firstInstanceOrNull<CategoryFilter>()?.state ?: 0].second
        return if (category.isEmpty()) getPopularAnime(page) else listing("$baseUrl/category/$category/page/$page/")
    }

    private suspend fun listing(url: String): AnimesPage {
        val response = client.get(url, ensureSuccess = false)
        // Past the last page the site answers 404
        if (response.code == 404) return response.close().let { AnimesPage(emptyList(), false) }
        if (!response.isSuccessful) throw Exception("HTTP error ${response.code}").also { response.close() }
        val document = response.useAsJsoup()
        val animes = document.select("article.post").mapNotNull { article ->
            val link = article.selectFirst("h2.entry-title a[href]") ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = link.text().ifEmpty { return@mapNotNull null }
                thumbnail_url = article.selectFirst("img")?.absUrl("src")
            }
        }
        return AnimesPage(animes, document.selectFirst("a.next.page-numbers") != null)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("The category only applies without search text"),
        CategoryFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray())

    // =============================== Details ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val document = client.get(getAnimeUrl(anime), CacheControl.FORCE_NETWORK).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) animeDetailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodeListParse(document) else episodes,
        )
    }

    private fun animeDetailsParse(document: Document) = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
        description = document.selectFirst("meta[property=og:description]")?.attr("content")
            ?.substringAfter("Synopsis:", "")?.trim()?.ifEmpty { null }
        genre = document.select("div.meta-category a, a[rel=category tag]").joinToString { it.text() }.ifEmpty { null }
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun episodeListParse(document: Document): List<SEpisode> {
        val episodes = document.select("div.mks_accordion_item").flatMap { item ->
            val heading = item.selectFirst(".mks_accordion_heading")?.text().orEmpty().replace("{NEW}", "").trim()
            item.select("a[href*=archive.toonworld4all]").map { link -> episode(link.absUrl("href"), heading.ifEmpty { link.text() }) }
        }.ifEmpty {
            // Movies link their archive page directly
            document.select("div.entry-content a[href*=archive.toonworld4all]").mapIndexed { index, link ->
                episode(link.absUrl("href"), if (index == 0) "Movie" else "Movie - Part ${index + 1}")
            }
        }
        return episodes.distinctBy { it.url }.reversed()
    }

    private fun episode(url: String, name: String) = SEpisode.create().apply {
        this.url = url
        this.name = name
        episode_number = EPISODE_REGEX.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: 0F
    }

    override fun getEpisodeUrl(episode: SEpisode) = episode.url

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val html = client.get(episode.url, CacheControl.FORCE_NETWORK).bodyString()
        val props = PROPS_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        return props.parseAs<ArchiveProps>().data.data.encodes
            .sortedByDescending { RESOLUTION_REGEX.find(it.readable?.codec.orEmpty())?.value?.toIntOrNull() ?: 0 }
            .flatMap { encode ->
                val quality = encode.readable?.codec.orEmpty()
                val size = encode.readable?.size?.let { " [$it]" }.orEmpty()
                encode.files.mapNotNull { file ->
                    val target = TOKEN_REGEX.find(file.link)?.groupValues?.get(1)?.let(::decryptToken) ?: return@mapNotNull null
                    if (!GdFlixExtractor.isGdFlixUrl(target) && !HubCloudExtractor.isHubCloudUrl(target)) return@mapNotNull null
                    Hoster(hosterUrl = target, hosterName = "$quality - ${file.host}$size", internalData = "$quality|$target")
                }
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val (quality, url) = hoster.internalData.split('|', limit = 2)
        val prefix = "$quality - "
        return if (GdFlixExtractor.isGdFlixUrl(url)) {
            gdFlixExtractor.videosFromUrl(url, prefix)
        } else {
            hubCloudExtractor.videosFromUrl(url, prefix)
        }
    }

    /** A redirect token is hex of a 16-byte IV followed by AES-CTR ciphertext of `{"url": ...}`. */
    private fun decryptToken(token: String): String? = runCatching {
        val raw = token.hexToBytes()
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(REDIRECT_KEY.hexToBytes(), "AES"), IvParameterSpec(raw.copyOfRange(0, 16)))
        String(cipher.doFinal(raw.copyOfRange(16, raw.size))).parseAs<RedirectToken>().url
    }.getOrNull()

    private fun String.hexToBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val gdFlixExtractor by lazy { GdFlixExtractor(client, headers) }
    private val hubCloudExtractor by lazy { HubCloudExtractor(client, headers) }

    companion object {
        private const val REDIRECT_KEY = "556151c9cefdee6ea51aec956e6b8682312bb609c0167d4adc71f365a928920f"
        private val PROPS_REGEX = Regex("""window\.__PROPS__\s*=\s*(\{.*?\})\s*;?\s*</script>""", RegexOption.DOT_MATCHES_ALL)
        private val TOKEN_REGEX = Regex("""/redirect/([0-9a-fA-F]{34,})""")
        private val EPISODE_REGEX = Regex("""(?i)Episode\s*(\d+)""")
        private val RESOLUTION_REGEX = Regex("""\d{3,4}(?=p)""")

        private val CATEGORIES = listOf(
            "Latest" to "",
            "Anime" to "anime",
            "Hindi Dub" to "hindi-dub",
            "Tamil Dub" to "tamil-dub",
            "Telugu Dub" to "telugu-dub",
            "Malayalam" to "malayalam",
            "Crunchyroll" to "crunchyroll",
            "Netflix" to "netflix",
            "Amazon Prime Video" to "amazon-prime-video",
            "Disney" to "disney",
            "Disney Junior" to "disney-junior",
            "Hotstar" to "hotstar",
            "Jio Cinema" to "jio-cinema",
            "Sony YAY" to "sony-yay",
            "Hungama TV" to "hungama-tv",
            "Pogo" to "pogo",
            "Nick HD" to "nick-hd",
            "Discovery Kids" to "discovery-kids",
            "ZEE5" to "zee5",
        )
    }
}
