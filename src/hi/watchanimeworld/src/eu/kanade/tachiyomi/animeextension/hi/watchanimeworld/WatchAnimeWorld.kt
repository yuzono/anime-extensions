package eu.kanade.tachiyomi.animeextension.hi.watchanimeworld

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class WatchAnimeWorld : AnimeStream() {

    // The site has no /anime archive, so its catalog is browsed by dub language
    override val supportsLatest = false

    override val fetchFilters = false

    override fun popularAnimeUrl(page: Int) = "$baseUrl/language/hindi/page/$page/"

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        if (query.isNotEmpty()) return textSearchUrl(page, query)
        val language = filters.filterIsInstance<LanguageFilter>().firstOrNull()?.slug ?: "hindi"
        return "$baseUrl/language/$language/page/$page/"
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Search text ignores the filter"),
        LanguageFilter(),
    )

    private class LanguageFilter : AnimeFilter.Select<String>("Language", LANGUAGES.map { it.first }.toTypedArray()) {
        val slug get() = LANGUAGES[state].second
    }

    // The site lists episodes oldest first
    override fun episodeListParse(document: Document): List<SEpisode> = super.episodeListParse(document)
        .sortedWith(compareByDescending<SEpisode> { SEASON_REGEX.find(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }.thenByDescending { it.episode_number })

    // Episodes are numbered "<season>x<episode>"
    override fun getEpisodeNumber(epNum: String) = epNum.substringAfter('x').toFloatOrNull() ?: 0F

    override fun getEpisodeName(element: Element, epNum: String): String {
        val title = element.selectFirst(".epl-title")?.text().orEmpty()
        val number = epNum.split('x').let { if (it.size == 2) "S${it[0]} E${it[1]}" else "$episodePrefix $epNum" }
        return if (title.isEmpty()) number else "$number - $title"
    }

    // ============================ Video Links =============================

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val httpUrl = url.toHttpUrl()
        val prefix = "$name - "
        return when {
            httpUrl.host.endsWith("nekomux.com") -> nekomuxVideos(url, prefix)
            httpUrl.encodedPath.endsWith("abyss-multilang.php") -> {
                val links = httpUrl.queryParameter("data")
                    ?.let { Base64.decode(it, Base64.DEFAULT).toString(Charsets.UTF_8).parseAs<List<LanguageLink>>() }
                    .orEmpty()
                links.parallelCatchingFlatMap { link ->
                    val id = link.link ?: return@parallelCatchingFlatMap emptyList()
                    val embed = if (id.startsWith("http")) id else "$ABYSS_URL$id"
                    abyssExtractor.videosFromUrl(embed, "$prefix${link.language ?: "Abyss"} - ")
                }
            }
            AbyssExtractor.isAbyssHost(httpUrl.host) -> abyssExtractor.videosFromUrl(url, prefix)
            else -> emptyList()
        }
    }

    // The player's source endpoint returns a short-lived multi-audio HLS playlist
    private suspend fun nekomuxVideos(url: String, prefix: String): List<Video> {
        val playerUrl = url.substringBefore('?').trimEnd('/')
        val origin = "https://${url.toHttpUrl().host}/"
        val sourceHeaders = headers.newBuilder()
            .set("Referer", playerUrl)
            .set("Accept", "application/json")
            .build()
        val source = client.get("$playerUrl/source", sourceHeaders).parseAs<NekomuxSource>()
        val playlist = source.url?.takeIf { source.ok } ?: return emptyList()
        return playlistUtils.extractFromHls(playlist, referer = origin, videoNameGen = { "${prefix}Multi-Audio - $it" })
    }

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    @Serializable
    private class LanguageLink(val language: String? = null, val link: String? = null)

    @Serializable
    private class NekomuxSource(val ok: Boolean = false, val url: String? = null)

    companion object {
        private const val ABYSS_URL = "https://play.abyssplayer.com/"
        private val SEASON_REGEX = Regex("""^S(\d+) E""")

        private val LANGUAGES = listOf(
            "Hindi" to "hindi",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
            "Malayalam" to "malayalam",
            "Kannada" to "kannada",
            "Bengali" to "bengali",
        )
    }
}
