package eu.kanade.tachiyomi.animeextension.pt.dattebayobr

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class DattebayoBR : AniSource() {
    override val supportsLatest = true

    override fun headersBuilder(): okhttp3.Headers.Builder = okhttp3.Headers.Builder()
        .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        .add("Accept", "*/*")
        .add("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
        .add("X-Requested-With", "XMLHttpRequest")

    // Popular
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET(baseUrl, headers)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()

        val animes = document
            .select("div.ultimosAnimesHomeItem")
            .map { element ->
                SAnime.create().apply {
                    val anchor = element.selectFirst("a")!!

                    title = element
                        .selectFirst(".ultimosAnimesHomeItemInfosNome")
                        ?.text()
                        ?: "Sem título"

                    setUrlWithoutDomain(anchor.attr("href"))

                    thumbnail_url = element
                        .selectFirst(".ultimosAnimesHomeItemImg img")
                        ?.attr("abs:src")
                }
            }
        return AnimesPage(animes, hasNextPage = true)
    }

    // Latest
override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(GET(baseUrl, headers)).awaitSuccess().use(::latestParse)

    override fun latestParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()

        val animes = document
            .select("div.ultimosEpisodiosHomeItem")
            .mapNotNull { element ->
                SAnime.create().apply {
                    title = element
                        .selectFirst(".ultimosEpisodiosHomeItemInfosNome")
                        ?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null

                    val anchor = element.selectFirst("a")!!

                    setUrlWithoutDomain(anchor.attr("href"))

                    thumbnail_url = element
                        .selectFirst(".ultimosEpisodiosHomeItemImg img")
                        ?.attr("abs:src")
                }
            }
        return AnimesPage(animes, hasNextPage = false)
    }

    // Search
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(GET("$baseUrl/busca?busca=$query&page=$page", headers)).awaitSuccess().use(::searchParse)

    private fun searchParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()

        val animes = document
            .select("div.ultimosAnimesHomeItem")
            .map { element ->
                SAnime.create().apply {
                    val anchor = element.selectFirst("a")!!

                    title = element
                        .selectFirst(".ultimosAnimesHomeItemInfosNome")
                        ?.text()
                        ?: "Sem título"

                    setUrlWithoutDomain(anchor.attr("href"))

                    thumbnail_url = element
                        .selectFirst(".ultimosAnimesHomeItemImg img")
                        ?.attr("abs:src")
                }
            }

        val hasNextPage = document.selectFirst("div.letterBox a:contains(»)")
            ?.attr("href")
            ?.contains("page=") == true

        return AnimesPage(animes, hasNextPage)
    }

    override fun animeDetailsRequest(anime: SAnime): Request {
        val animeMenuSelector = ".controlesBoxItem a[title='Lista de Episódios']"

        val animeUrl = if ("videos" in anime.url) {
            val doc = client.newCall(GET(baseUrl + anime.url, headers)).execute().asJsoup()
            val menu = doc.selectFirst(animeMenuSelector)
            menu!!.attr("href")
        } else {
            baseUrl + anime.url
        }

        return GET(animeUrl, headers)
    }

    // Details
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        var updatedAnime = anime
        var updatedEpisodes = episodes
        if (fetchDetails) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedAnime = detailsParse(response).apply { url = anime.url }
            }
        }
        if (fetchEpisodes) {
            client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess().use { response ->
                updatedEpisodes = episodesParse(response)
            }
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun detailsParse(response: Response): SAnime {
        val document = response.useAsJsoup()

        return SAnime.create().apply {
            title = document.selectFirst(".tituloPage h1")
                ?.text()
                ?: "Sem título"

            thumbnail_url = document
                .selectFirst(".aniInfosSingleCapa img")
                ?.attr("abs:src")

            description = document
                .selectFirst(".aniInfosSingleSinopse p")
                ?.text()

            genre = document
                .select(".aniInfosSingleGeneros span")
                .joinToString { it.text() }

            status = when (
                document.selectFirst(".anime_status span")
                    ?.text()
                    ?.lowercase()
            ) {
                "completo" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }

            initialized = true
        }
    }

    // Episodes
    private fun parseEpisodeElement(element: Element): SEpisode? {
        try {
            val anchor = element.selectFirst("a") ?: return null
            val episodeNumText = element.selectFirst(".ultimosEpisodiosHomeItemInfosNum")
                ?.text()
                ?.replace("Episódio", "")
                ?: return null

            val episodeNumber = episodeNumText
                .replace(",", ".")
                .toFloatOrNull()

            return SEpisode.create().apply {
                setUrlWithoutDomain(anchor.attr("href"))
                name = "Episódio $episodeNumText"
                episode_number = episodeNumber ?: 0f
                date_upload = element.selectFirst(".lancaster_episodio_info_data")?.text().let(dateFormatter::tryParse)
            }
        } catch (_: Exception) {
            return null
        }
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val seenUrls = mutableSetOf<String>()

        val baseAnimeUrl = response.request.url.toString()
            .substringBefore("/page/")
            .removeSuffix("/")

        var currentPage = 1

        while (true) {
            val pageUrl = if (currentPage == 1) {
                baseAnimeUrl
            } else {
                "$baseAnimeUrl/page/$currentPage"
            }

            val responsePage = client.newCall(GET(pageUrl, headers)).execute()
            val document = responsePage.useAsJsoup()

            val pageEpisodes = document.select("div.ultimosEpisodiosHomeItem")
            if (pageEpisodes.isEmpty()) break

            var addedAny = false

            pageEpisodes.forEach { element ->
                val episode = parseEpisodeElement(element) ?: return@forEach
                if (seenUrls.add(episode.url)) {
                    episodes.add(episode)
                    addedAny = true
                }
            }

            if (!addedAny) break

            currentPage++
        }

        if (episodes.isEmpty()) return emptyList()

        return episodes
            .sortedByDescending { ep ->
                ep.episode_number.takeIf { it > 0f } ?: Float.MAX_VALUE
            }
            .mapIndexed { index, ep ->
                ep.apply {
                    if (episode_number <= 0f) {
                        episode_number = (episodes.size - index).toFloat()
                    }
                }
            }
    }

    private val dateFormatter by lazy { SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", Locale("pt", "BR")) }

    // Videos
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val episodeUrl = response.request.url.toString()

        // 1. Select only the tabs that exist in HTML. This prevents the code from attempting to process “id 2” if it does not exist in AbasBox.
        val activeAbas = document.select("div.AbasBox div.Aba")

        return activeAbas.parallelCatchingFlatMapBlocking { aba ->
            val abaType = aba.attr("aba-type")
            val qualityName = aba.text()

            // 2. Locate the player container corresponding to that tab.
            val container = document.getElementById(abaType) ?: return@parallelCatchingFlatMapBlocking emptyList()

            // 3. Extract the specific script from this container.
            val scriptData = container.selectFirst("script")?.data() ?: ""
            val vidRegex = """var vid\s*=\s*['"](.*?)['"]""".toRegex()
            val urlQualidade = vidRegex.find(scriptData)?.groupValues?.get(1) ?: return@parallelCatchingFlatMapBlocking emptyList()

            val encodedUrl = java.net.URLEncoder.encode(urlQualidade, "UTF-8")
            val adUrl = "https://ads.animeyabu.net?url=$encodedUrl"

            val adHeaders = headersBuilder()
                .add("Referer", episodeUrl)
                .add("Origin", baseUrl)
                .build()

            val adRequest = Request.Builder().url(adUrl).headers(adHeaders).build()
            val adResponse = client.newCall(adRequest).awaitSuccess()
            val adBody = adResponse.bodyString()

            if (adBody.contains("publicidade")) {
                val jsonArray = JSONArray(adBody)
                if (jsonArray.length() > 0) {
                    val obj = jsonArray.getJSONObject(0)
                    val assinatura = obj.optString("publicidade", "")

                    if (assinatura.isNotBlank()) {
                        val urlFinal = urlQualidade + assinatura
                        return@parallelCatchingFlatMapBlocking Video(videoUrl = urlFinal, videoTitle = qualityName, headers = adHeaders).let(::listOf)
                    }
                }
            }
            emptyList()
        }
            .sortedByDescending { it.videoTitle }
    }
}
