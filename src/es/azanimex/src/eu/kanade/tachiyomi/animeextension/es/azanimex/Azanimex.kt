package eu.kanade.tachiyomi.animeextension.es.azanimex

import android.util.Log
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
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

@Source
abstract class Azanimex : AniSource() {

    override val supportsLatest = false

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularRequest(page: Int): Request {
        val url = if (page > 1) "$baseUrl/?query-22-page=$page" else baseUrl
        return GET(url)
    }

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(popularAnimeSelector()).map(::popularAnimeFromElement)
        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun popularAnimeSelector(): String = "li.wp-block-post"

    private fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.selectFirst("h2.wp-block-post-title a")?.attr("href") ?: "")
        title =
            element.selectFirst("h2.wp-block-post-title a")?.text()?.substringBefore("[") ?: ""
        thumbnail_url =
            element.selectFirst("figure.wp-block-post-featured-image img")?.attr("data-src")

        val genres = mutableListOf<String>()
        element.select("div[class*=taxonomy-genero] a").forEach { genres.add(it.text()) }
        element.select("div[class*=taxonomy-tipo] a")
            .forEach { genres.add("Tipo: ${it.text()}") }
        genre = genres.joinToString(", ")
    }

    private fun popularAnimeNextPageSelector(): String = "a.page-numbers:not(.prev):not(.next)"

    // ============================== Episodes ==============================
    private fun getPathFromUrl(url: String): String {
        val cleanUrl = url.replace("https://", "").replace("http://", "")
        return cleanUrl.substringAfter("/").replace("//", "/").replaceFirst("es/", "")
    }

    private fun episodesParse(document: Document): List<SEpisode> {
        val mainUrl = document.select("a.su-button[href*='.az-animex.com']").firstOrNull()
            ?.attr("href") ?: throw Exception("No se encontró la URL de los episodios")

        val updatedUrl = updateDomainInUrl(mainUrl)

        val path = getPathFromUrl(updatedUrl)

        val url1 = updatedUrl.substringAfter("https://").substringBefore("/")

        val apiUrl = "https://$url1/api?path=$path"

        val apiResponse = client.newCall(
            GET(apiUrl, headers = headers),
        ).execute()

        return try {
            val json = Json { ignoreUnknownKeys = true }
            val responseBody = apiResponse.body.string()
            val result = json.decodeFromString<OneDriveResponse>(responseBody)

            val episodes = mutableListOf<SEpisode>()

            result.file?.let { file ->
                if (file.name.endsWith(".mp4")) {
                    val episode = SEpisode.create().apply {
                        val animeurl = "https://$url1/api/raw/?path=$path"
                        name = file.name.substringAfter("] ").substringBeforeLast(" [")
                        episode_number = parseEpisodeNumber(file.name)
                        Log.d("Azanimex", "URL del anime: $animeurl")

                        url = animeurl
                    }
                    episodes.add(episode)
                }
            }

            result.folder?.value?.forEach { file ->
                if (file.name.endsWith(".mp4")) {
                    val episode = SEpisode.create().apply {
                        val fileUrl = URLEncoder.encode(file.name, "UTF-8")
                        val animeurl = "https://$url1/api/raw/?path=$path/$fileUrl"

                        // Ajuste para extraer correctamente el nombre del episodio
                        name = file.name.substringAfter("] ").substringBeforeLast(" [")
                        episode_number = parseEpisodeNumber(file.name)
                        Log.d("Azanimex", "URL del anime: $animeurl")

                        url = animeurl
                    }
                    episodes.add(episode)
                }
            }
            episodes.sortedByDescending { it.name }
        } catch (e: Exception) {
            throw Exception("Error al procesar los episodios: ${e.message}, Respuesta JSON: ")
        }
    }

    private fun parseEpisodeNumber(filename: String): Float {
        val regex = Regex("""-(\d+)\s*\[""")
        return regex.find(filename)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
    }

    private fun updateDomainInUrl(url: String): String = when {
        url.contains("series-am") -> url.replace("series-am", "series-am2")
        url.contains("series-nz") -> url.replace("series-nz", "series-nz2")
        else -> url
    }

    // =========================== Anime Details ===========================
    private fun detailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.select("span.post-info:contains(Título) + br").first()?.previousSibling()?.toString()?.trim() ?: ""

        val infoMap = document.select("span.post-info").associate { span ->
            val label = span.text().trim()
            val value = span.nextSibling()?.toString()?.trim() ?: ""
            label to value
        }

        description = document.select("div.su-spoiler-content").first()?.text()?.trim() ?: ""

        genre = infoMap["Géneros"]?.substringBefore(".")
        author = infoMap["Estudio"]
        status = when (infoMap["Episodios"]?.substringAfter("de ")?.trim()) {
            infoMap["Episodios"]?.substringBefore(" de")?.trim() -> SAnime.COMPLETED
            else -> SAnime.ONGOING
        }

        // Información adicional para la descripción
        val additionalInfo = buildString {
            appendLine("\n\nInformación:")
            if (!infoMap["Año"].isNullOrBlank()) appendLine("• Año: ${infoMap["Año"]}")
            if (!infoMap["Episodios"].isNullOrBlank()) appendLine("• Episodios: ${infoMap["Episodios"]}")
            if (!infoMap["Duración"].isNullOrBlank()) appendLine("• Duración: ${infoMap["Duración"]}")
            if (!infoMap["Fansub"].isNullOrBlank()) appendLine("• Fansub: ${infoMap["Fansub"]}")
            if (!infoMap["Versión"].isNullOrBlank()) appendLine("• Versión: ${infoMap["Versión"]}")
            if (!infoMap["Resolución"].isNullOrBlank()) appendLine("• Resolución: ${infoMap["Resolución"]}")
            if (!infoMap["Formato"].isNullOrBlank()) appendLine("• Formato: ${infoMap["Formato"]}")
        }

        description += additionalInfo
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime = anime, episodes = episodes)

        val document = client.newCall(GET(baseUrl + anime.url, headers)).awaitSuccess()
            .use { it.asJsoup() }

        return SAnimeUpdate(
            anime = if (fetchDetails) detailsParse(document).apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) episodesParse(document) else episodes,
        )
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
            val id = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_SEARCH$id", filters)
        }
        return client.newCall(searchRequest(page, query.removePrefix(PREFIX_SEARCH), filters))
            .awaitSuccess()
            .use(::searchParse)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = if (page > 1) {
            "$baseUrl/page/$page/?s=$query"
        } else {
            "$baseUrl/?s=$query"
        }

        return GET(url, headers)
    }

    private fun searchParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(searchAnimeSelector()).map(::searchAnimeFromElement)
        val hasNextPage = document.selectFirst(searchAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun searchAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()

        val urlElement = element.selectFirst("h2.wp-block-post-title a")
        anime.setUrlWithoutDomain(urlElement?.attr("href") ?: "")

        anime.title = urlElement?.text() ?: "Título desconocido"

        anime.thumbnail_url = element.selectFirst("figure.gs-hover-scale-img img")?.attr("src") ?: ""
        Log.d("Azanimex", "URL de la imagen: ${anime.thumbnail_url}")

        val genres = element.select("div.taxonomy-tipo a, div.taxonomy-version a").joinToString { it.text() }
        anime.genre = genres.ifEmpty { "Desconocido" }

        return anime
    }

    private fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    private fun searchAnimeSelector(): String = popularAnimeSelector()

    // ============================ Video URLS =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val videoUrl = episode.url
        val video = Video(videoUrl = videoUrl, videoTitle = "az-animex")
        return listOf(video).toHosterList()
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
