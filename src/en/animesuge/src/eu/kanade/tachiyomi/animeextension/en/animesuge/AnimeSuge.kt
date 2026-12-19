package eu.kanade.tachiyomi.animeextension.en.animesuge

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.anikototheme.AnikotoTheme
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.rc4
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

@Source
abstract class AnimeSuge :
    AnikotoTheme(
        hosterNames = listOf("HD-1", "HD-2", "Vidstream-2", "VidPlay"), // seed/fallback only
    ) {

    // ============================== Popular ===============================

    override fun popularAnimeSelector() = "div.main-card > div.item, div.items > div.item, div.item"

    override fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        val nameLink = element.selectFirst("div.name a")
        val link = nameLink ?: element.selectFirst("a.poster") ?: error("Anime link not found")
        setUrlWithoutDomain(EP_URL_SUFFIX_REGEX.replace(link.absUrl("href").substringBefore("?"), ""))
        title = nameLink?.let(::getTitle)?.takeIf { it.isNotEmpty() }
            ?: element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotEmpty() }
            ?: error("Anime title not found")
        thumbnail_url = element.selectFirst("img")?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
    }

    // =========================== Anime Details ============================

    override fun parseAnimeDetails(document: Document): SAnime {
        val metaRows = document.select(".meta > div")
        fun metaRow(label: String) = metaRows.firstOrNull {
            it.firstElementChild()?.text()?.removeSuffix(":").equals(label, ignoreCase = true)
        }
        fun metaText(label: String) = metaRow(label)?.selectFirst("span")?.text().orEmpty()
        fun metaLinks(label: String) = metaRow(label)?.select("a")?.joinToString { it.text() }.orEmpty()

        val studios = metaLinks("Studios")
        val score = getFancyScore(metaText("MAL"))

        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())
            animeId(document)?.let { url += "#$it" }
            title = getTitle(document.selectFirst("h1.title")!!)
            thumbnail_url = document.selectFirst("#media-info .poster img")?.absUrl("src")?.takeIf { it.isNotEmpty() }
            genre = metaLinks("Genre")
            author = studios.ifEmpty { null }
            status = parseStatus(metaText("Status"))
            description = buildString {
                if (scorePosition == SCORE_POS_TOP && score.isNotEmpty()) appendLine(score).appendLine()

                val synopsis = document.selectFirst(".description .full div")?.text()
                    ?: document.selectFirst(".description .short div")?.text()
                synopsis?.takeIf { it.isNotEmpty() }?.let { appendLine(it).appendLine() }

                listOf("Type", "Premiered", "Aired", "Duration").forEach { label ->
                    val value = metaText(label).let {
                        if (label == "Duration" && it.isNotEmpty() && it.all(Char::isDigit)) "$it min" else it
                    }
                    if (value.isNotEmpty()) appendLine("$label: $value")
                }
                if (studios.isNotEmpty()) appendLine("Studio: $studios")

                if (scorePosition == SCORE_POS_BOTTOM && score.isNotEmpty()) appendLine().append(score)
            }.trim()
        }
    }

    // ============================== Related ===============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val animeUrl = anime.url.substringBefore("#")
        val document = client.get(baseUrl + animeUrl, docHeaders).useAsJsoup()
        val seen = mutableSetOf(animeUrl)

        val seasons = if (document.selectFirst("#ani-seasons") != null) {
            animeId(document)?.let { fetchSeasons(it, animeUrl, seen) }.orEmpty()
        } else {
            emptyList()
        }

        val recommended = document.select("div.anime.mini-card a.item").mapNotNull { element ->
            val path = animePath(element.absUrl("href")) ?: return@mapNotNull null
            val nameElement = element.selectFirst("p.name")
            val title = nameElement?.let(::getTitle)?.takeIf { it.isNotEmpty() }
                ?: element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            SAnime.create().apply {
                url = path
                this.title = title
                thumbnail_url = element.selectFirst("img")?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
            }
        }

        return listOf(Related("Seasons", seasons), Related("Recommended", recommended))
            .filter { it.animes.isNotEmpty() }
    }

    private suspend fun fetchSeasons(animeId: String, animeUrl: String, seen: MutableSet<String>): List<SAnime> = client.get("$baseUrl/api/seasons/$animeId", ajaxHeaders(baseUrl + animeUrl))
        .parseResult()
        ?.select("a.swiper-slide:not(.active)")
        ?.mapNotNull { element ->
            val path = animePath(element.attr("href")) ?: return@mapNotNull null
            val title = element.selectFirst("span")?.text()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            SAnime.create().apply {
                url = path
                this.title = title
                thumbnail_url = element.selectFirst(".swiper-banner")?.attr("style")
                    ?.let { BANNER_REGEX.find(it)?.groupValues?.get(1) }
            }
        }
        .orEmpty()

    // ============================== Episodes ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val animeUrl = anime.url.substringBefore("#")
        val knownId = anime.url.substringAfter("#", "")

        val page = if (fetchDetails || (fetchEpisodes && knownId.isEmpty())) {
            async { client.get(baseUrl + animeUrl, docHeaders).useAsJsoup() }
        } else {
            null
        }

        val details = if (fetchDetails) async { parseAnimeDetails(page!!.await()) } else null
        val episodeList = if (fetchEpisodes) {
            async {
                val id = knownId.ifEmpty { animeId(page!!.await()) }
                    ?: error("Anime ID not found")
                fetchEpisodeList(id, animeUrl)
            }
        } else {
            null
        }

        SAnimeUpdate(details?.await() ?: anime, episodeList?.await() ?: episodes)
    }

    private suspend fun fetchEpisodeList(animeId: String, animeUrl: String): List<SEpisode> {
        val document = client.get(
            "$baseUrl/ajax/episode/list/$animeId?vrf=${vrfEncrypt(animeId)}",
            ajaxHeaders(baseUrl + animeUrl),
        ).parseResult() ?: return emptyList()

        return document.select("a[data-ids]")
            .map { episodeFromElement(it, animeUrl) }
            .reversed()
    }

    // The url is read back by the theme: the server ids, then the episode page. The theme only asks its
    // mapper API for extra servers when the url also carries mal/slug/ts, so they are left out on purpose.
    private fun episodeFromElement(element: Element, animeUrl: String): SEpisode {
        val epNum = element.text().ifEmpty { element.attr("data-slug") }
        // Untitled episodes carry "Episode <num>" as their title
        val epTitle = element.attr("title").ifBlank { element.attr("data-num") }.trim()
            .takeUnless { it == epNum || it.equals("Episode $epNum", ignoreCase = true) }
            .orEmpty()

        return SEpisode.create().apply {
            url = "${element.attr("data-ids")}&epurl=$animeUrl/ep-$epNum"
            name = "Episode $epNum" + if (useEpisodeTitles && epTitle.isNotEmpty()) ": $epTitle" else ""
            episode_number = epNum.toFloatOrNull() ?: 0f
            date_upload = (element.attr("data-timestamp").toLongOrNull() ?: 0L) * 1000L
            fillermark = isFiller(element)
            scanlator = listOfNotNull(
                "Sub".takeIf { element.attr("data-sub") == "1" },
                "Dub".takeIf { element.attr("data-dub") == "1" },
            ).joinToString(" / ").ifEmpty { "Raw" }
        }
    }

    // ============================ Video List ==============================

    // The site lists servers as div.server-type > div.server-list > div.server, while the theme reads
    // div.servers > div.type > li, so the list is rebuilt in that shape for the theme to parse
    override fun parseServerListData(document: Document): List<VideoData> {
        val servers = Element("div").addClass("servers")
        document.select("div.server-type").forEach { type ->
            val typeElement = servers.appendElement("div").addClass("type").attr("data-type", type.attr("data-type"))
            // The site only serves opaque link ids, so anything that is a url is skipped rather than fetched
            type.select("div.server").filter { "://" !in it.attr("data-link-id") }.forEach { server ->
                typeElement.appendElement("li")
                    .attr("data-link-id", server.attr("data-link-id"))
                    .text(server.text())
            }
        }

        return super.parseServerListData(Document.createShell(document.baseUri()).apply { body().appendChild(servers) })
    }

    // ============================ Helpers & VRF ===========================

    private fun animeId(document: Document): String? = document.selectFirst("[data-id]")?.attr("data-id")
        ?: MANGA_ID_REGEX.find(document.html())?.groupValues?.get(1)

    // The seasons fragment has no base uri, so a relative href is used as it is
    private fun animePath(href: String): String? = (href.toHttpUrlOrNull()?.encodedPath ?: href.substringBefore("?"))
        .let { EP_URL_SUFFIX_REGEX.replace(it, "") }
        .takeIf { it.startsWith("/anime/") }

    // The ajax endpoints answer with a `result` that isn't a string (false or null) when there is nothing to list
    private fun Response.parseResult(): Document? = parseAs<JsonElement>()["result"]
        ?.jsonPrimitive
        ?.takeIf { it.isString }
        ?.content
        ?.let { Jsoup.parseBodyFragment(it) }

    private fun ajaxHeaders(referer: String): Headers = docHeaders.newBuilder()
        .set("Accept", "application/json, text/javascript, */*; q=0.01")
        .set("Referer", referer)
        .set("X-Requested-With", "XMLHttpRequest")
        .build()

    override fun vrfEncrypt(input: String): String {
        val encoded = URLEncoder.encode(input, "UTF-8").replace("+", "%20")
        val encrypted = Base64.encodeToString(rc4(VRF_KEY, encoded.toByteArray()), Base64.URL_SAFE or Base64.NO_WRAP)
        val shifted = Base64.encodeToString(shiftCharCodes(encrypted), Base64.URL_SAFE or Base64.NO_WRAP)
        return rot13(shifted)
    }

    private fun shiftCharCodes(input: String) = ByteArray(input.length) { i ->
        (input[i].code + VRF_SHIFTS[i % VRF_SHIFTS.size]).toByte()
    }

    private fun rot13(input: String) = buildString(input.length) {
        input.forEach { c ->
            append(
                when (c) {
                    in 'a'..'z' -> 'a' + (c - 'a' + 13) % 26
                    in 'A'..'Z' -> 'A' + (c - 'A' + 13) % 26
                    else -> c
                },
            )
        }
    }

    companion object {
        private val MANGA_ID_REGEX = Regex("""mangaId\s*=\s*(\d+)""")
        private val BANNER_REGEX = Regex("""url\(['"]?([^'")]+)['"]?\)""")

        private val VRF_KEY = "ysJhV6U27FVIjjuk".toByteArray()
        private val VRF_SHIFTS = intArrayOf(-3, 3, -4, 2, -2, 5, 4, 5)
    }
}
