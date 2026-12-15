package eu.kanade.tachiyomi.animeextension.es.pelisplushd

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.pelisplus.Filters
import eu.kanade.tachiyomi.multisrc.pelisplus.PelisPlus
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.catchingFlatMap
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Pelisplushd : PelisPlus() {

    companion object {
        private val REGEX_VIDEO_OPTS = "'(https?://[^']*)'".toRegex()
        private val REGEX_EPISODE_HASH = """s(\d+)-e(\d+)""".toRegex()
    }

    override fun popularAnimeSelector(): String = "div.Posters a.Posters-link"

    override fun popularAnimeUrl(page: Int): String = "$baseUrl/series?page=$page"

    override fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        setUrlWithoutDomain(element.select("a").attr("abs:href"))
        title = element.select("a div.listing-content p").text()
        thumbnail_url = element.select("a img").attr("src").replace("/w154/", "/w200/")
    }

    override fun popularAnimeNextPageSelector(): String = "a.page-link[rel=next]"

    override fun parseEpisodeList(document: Document, pageUrl: String): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        if (pageUrl.contains("/pelicula/")) {
            val episode = SEpisode.create().apply {
                episode_number = 1F
                name = "PELÍCULA"
                setUrlWithoutDomain(pageUrl)
            }
            episodes.add(episode)
        } else {
            document.select("div.tab-content div a").forEachIndexed { index, element ->
                val episode = SEpisode.create().apply {
                    episode_number = (index + 1).toFloat()
                    name = element.text()
                    setUrlWithoutDomain(element.attr("abs:href"))
                }
                episodes.add(episode)
            }
        }
        return episodes.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode).toHttpUrl()
        val hash = episodeUrl.fragment?.let(REGEX_EPISODE_HASH::matchEntire)
        val segments = episodeUrl.pathSegments
        val servers = when {
            hash != null -> episodeServers(episodeUrl, hash.groupValues[1], hash.groupValues[2])

            // Episodes stored before the site moved to anchors: /serie/<slug>/temporada/<season>/capitulo/<episode>
            segments.size == 6 && segments[0] == "serie" && segments[2] == "temporada" && segments[4] == "capitulo" -> {
                val seriesUrl = episodeUrl.newBuilder()
                    .encodedPath("/")
                    .addPathSegment("serie")
                    .addPathSegment(segments[1])
                    .build()
                episodeServers(seriesUrl, segments[3], segments[5])
            }

            else -> movieServers(episodeUrl)
        }

        return servers.catchingFlatMap { server ->
            if (server.url.contains("embed69.org")) {
                embed69Hosters(server.url)
            } else {
                listOf(serverHoster(server.url, serverName = server.name))
            }
        }
    }

    // Series episodes are "/serie/<slug>#s<season>-e<episode>"; the page loads their servers from this endpoint
    private suspend fun episodeServers(seriesUrl: HttpUrl, season: String, number: String): List<EpisodeServerDto> {
        val endpoint = seriesUrl.newBuilder()
            .fragment(null)
            .addPathSegment("episodio")
            .addPathSegment(season)
            .addPathSegment(number)
            .build()
        return client.get(endpoint, CacheControl.FORCE_NETWORK).parseAs<EpisodeResponseDto>().data.servers
    }

    private suspend fun movieServers(episodeUrl: HttpUrl): List<EpisodeServerDto> {
        val document = client.get(episodeUrl, CacheControl.FORCE_NETWORK).useAsJsoup()
        val data = document.selectFirst("script:containsData(video[1] = )")?.data() ?: return emptyList()

        return REGEX_VIDEO_OPTS.findAll(data).map { it.groupValues[1] }
            .filter { it.contains("embed69.org") }
            .map { EpisodeServerDto(url = it) }
            .toList()
    }

    private suspend fun embed69Hosters(opt: String): List<Hoster> {
        val docResponse = client.get(opt, CacheControl.FORCE_NETWORK).useAsJsoup()
        val cryptoScript = docResponse.selectFirst("script:containsData(let dataLink)")?.data()
        if (cryptoScript.isNullOrBlank()) {
            return docResponse.select("li[onclick]")
                .flatMap { fetchUrls(it.attr("onclick")) }
                .map { serverHoster(it) }
        }

        val jsLinksMatch = cryptoScript.substringAfter("let dataLink =").substringBefore("];") + "]"
        return jsLinksMatch.parseAs<List<DataLinkDto>>().parallelCatchingFlatMap { data ->
            val sortEmbeds = data.sortedEmbeds
            val payload = DecryptRequestDto(sortEmbeds.mapNotNull { it?.link }).toJsonRequestBody()

            val decryptedLinks = client.post("https://embed69.org/api/decrypt", payload)
                .parseAs<Embed69Dto>().links

            decryptedLinks.mapNotNull {
                val link = it.link
                if (link.isEmpty()) return@mapNotNull null
                val server = sortEmbeds.getOrNull(it.index)?.servername ?: "Embed69"
                serverHoster(link, data.videoLanguage ?: "", server)
            }
        }
    }

    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        val tagFilter = filterList.find { it is Tags } as Tags

        return when {
            query.isNotBlank() -> "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("s", query)
                .addQueryParameter("page", page.toString())
                .build()
                .toString()
            genreFilter.state != 0 -> "$baseUrl/${genreFilter.toUriPart()}?page=$page"
            tagFilter.state.isNotBlank() -> "$baseUrl/year".toHttpUrl().newBuilder()
                .addPathSegment(tagFilter.state.trim())
                .addQueryParameter("page", page.toString())
                .build()
                .toString()
            else -> "$baseUrl/peliculas?page=$page"
        }
    }

    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.fiche-title")!!.ownText()
        thumbnail_url = document.selectFirst(".fiche-poster img")?.absUrl("src")?.replace("/w154/", "/w500/")
        description = document.selectFirst(".fiche-synopsis")?.text()
        genre = document.select("a.item-meta-tag").joinToString { it.text() }
        status = if (document.location().contains("/serie/")) SAnime.UNKNOWN else SAnime.COMPLETED
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro de año"),
        GenreFilter(),
        AnimeFilter.Header("Busqueda por año"),
        Tags("Año"),
    )

    private class GenreFilter :
        Filters.UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<selecionar>", ""),
                Pair("Peliculas", "peliculas"),
                Pair("Series", "series"),
                Pair("Doramas", "generos/dorama"),
                Pair("Animes", "animes"),
                Pair("Acción", "generos/accion"),
                Pair("Animación", "generos/animacion"),
                Pair("Aventura", "generos/aventura"),
                Pair("Ciencia Ficción", "generos/ciencia-ficcion"),
                Pair("Comedia", "generos/comedia"),
                Pair("Crimen", "generos/crimen"),
                Pair("Documental", "generos/documental"),
                Pair("Drama", "generos/drama"),
                Pair("Fantasía", "generos/fantasia"),
                Pair("Foreign", "generos/foreign"),
                Pair("Guerra", "generos/guerra"),
                Pair("Historia", "generos/historia"),
                Pair("Misterio", "generos/misterio"),
                Pair("Pelicula de Televisión", "generos/pelicula-de-la-television"),
                Pair("Romance", "generos/romance"),
                Pair("Suspense", "generos/suspense"),
                Pair("Terror", "generos/terror"),
                Pair("Western", "generos/western"),
            ),
        )

    private class Tags(name: String) : AnimeFilter.Text(name)

    @Serializable
    class DataLinkDto(
        @SerialName("video_language")
        val videoLanguage: String? = null,
        val sortedEmbeds: List<SortedEmbedsDto?> = emptyList(),
    )

    @Serializable
    class SortedEmbedsDto(
        val link: String? = null,
        val servername: String? = null,
    )

    @Serializable
    private class EpisodeResponseDto(val data: EpisodeDataDto)

    @Serializable
    private class EpisodeDataDto(val servers: List<EpisodeServerDto> = emptyList())

    @Serializable
    private class EpisodeServerDto(
        val name: String = "",
        val url: String,
    )

    @Serializable
    private class DecryptRequestDto(private val links: List<String>)

    @Serializable
    class Embed69Dto(val links: List<Embed69Links>)

    @Serializable
    class Embed69Links(
        val index: Int,
        val link: String,
    )
}
