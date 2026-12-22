package eu.kanade.tachiyomi.animeextension.es.cuevana

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animeextension.es.cuevana.models.AnimeEpisodesList
import eu.kanade.tachiyomi.animeextension.es.cuevana.models.PopularAnimeList
import eu.kanade.tachiyomi.animeextension.es.cuevana.models.Videos
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import keiyoushi.utils.catchingFlatMapBlocking
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class CuevanaEu :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val json = Json { ignoreUnknownKeys = true }

    private val preferences by getPreferencesLazy()

    companion object {
        // Old domains: keep in sync with their deeplink in build.gradle.kts
        private val LEGACY_HOSTS = setOf("www.cuevana3.eu", "cuevana3.eu")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("[LAT]", "[ENG]", "[CAST]", "[JAP]")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf(
            "Tomatomatela", "YourUpload", "Doodstream", "Okru",
            "Voe", "StreamTape", "StreamWish", "Filemoon",
            "FileLions",
        )
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(GET("$baseUrl/peliculas/estrenos/page/$page", headers)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = mutableListOf<SAnime>()
        val hasNextPage = document.select("nav.navigation > div.nav-links > a.next.page-numbers").any()
        val script = document.selectFirst("script:containsData({\"props\":{\"pageProps\":{)")!!.data()

        val responseJson = json.decodeFromString<PopularAnimeList>(script)
        responseJson.props?.pageProps?.movies?.forEach { animeItem ->
            val anime = SAnime.create()
            val preSlug = animeItem.url?.slug ?: ""
            val type = if (preSlug.startsWith("series")) "ver-serie" else "ver-pelicula"

            anime.title = animeItem.titles?.name ?: ""
            anime.thumbnail_url = animeItem.images?.poster?.replace("/original/", "/w200/") ?: ""
            anime.description = animeItem.overview
            anime.setUrlWithoutDomain("/$type/${animeItem.slug?.name}")
            animeList.add(anime)
        }

        return AnimesPage(animeList, hasNextPage)
    }

    private fun episodesParse(response: Response): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val document = response.asJsoup()
        if (response.request.url.toString().contains("/ver-serie/")) {
            val script = document.selectFirst("script:containsData({\"props\":{\"pageProps\":{)")!!.data()
            val responseJson = json.decodeFromString<AnimeEpisodesList>(script)
            responseJson.props?.pageProps?.thisSerie?.seasons?.forEach {
                it.episodes.forEach { ep ->
                    val episode = SEpisode.create()
                    ep.releaseDate?.substringBefore("T")?.let { date ->
                        episode.date_upload = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH).tryParse(date)
                    }
                    episode.name = "T${ep.slug?.season} - Episodio ${ep.slug?.episode}"
                    episode.episode_number = ep.number?.toFloat()!!
                    episode.setUrlWithoutDomain("/episodio/${ep.slug?.name}-temporada-${ep.slug?.season}-episodio-${ep.slug?.episode}")
                    episodes.add(episode)
                }
            }
        } else {
            val episode = SEpisode.create().apply {
                episode_number = 1f
                name = "PELÍCULA"
            }
            episode.setUrlWithoutDomain(response.request.url.toString())
            episodes.add(episode)
        }
        return episodes.reversed()
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().use(::videoParse).toHosterList()

    private fun videoParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val script = document.selectFirst("script:containsData({\"props\":{\"pageProps\":{)")!!.data()
        val responseJson = json.decodeFromString<AnimeEpisodesList>(script)
        return if (response.request.url.toString().contains("/episodio/")) {
            responseJson.props?.pageProps?.episode?.videos?.let(::serverIterator)
        } else {
            responseJson.props?.pageProps?.thisMovie?.videos?.let(::serverIterator)
        } ?: emptyList()
    }

    private fun serverIterator(videos: Videos): List<Video> = listOf(
        videos.latino to "[LAT]",
        videos.spanish to "[CAST]",
        videos.english to "[ENG]",
        videos.japanese to "[JAP]",
    ).map { (list, lang) ->
        list.mapNotNull { it.result } to lang
    }.flatMap { (list, lang) ->
        list.catchingFlatMapBlocking { server ->
            val body = client.newCall(GET(server)).execute().useAsJsoup()
            val url = body.selectFirst("script:containsData(var message)")?.data()
                ?.substringAfter("var url = '")?.substringBefore("'") ?: ""
            loadExtractor(url, lang)
        }
    }

    private suspend fun loadExtractor(url: String, prefix: String = ""): List<Video> {
        val embedUrl = url.lowercase()
        return when {
            embedUrl.contains("yourupload") -> {
                YourUploadExtractor(client).videoFromUrl(url, headers = headers)
            }

            embedUrl.contains("doodstream") || embedUrl.contains("dood.") -> {
                DoodExtractor(client).videoFromUrl(url, "$prefix DoodStream")?.let(::listOf)
            }

            embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                OkruExtractor(client).videosFromUrl(url, prefix, true)
            }

            embedUrl.contains("voe") -> {
                VoeExtractor(client, headers).videosFromUrl(url, prefix)
            }

            embedUrl.contains("streamtape") -> {
                StreamTapeExtractor(client).videoFromUrl(url, "$prefix StreamTape")?.let(::listOf)
            }

            embedUrl.contains("wishembed") || embedUrl.contains("streamwish") || embedUrl.contains("wish") -> {
                StreamWishExtractor(client, headers).videosFromUrl(url) { "$prefix StreamWish:$it" }
            }

            // Byse is Filemoon's platform and rotates its hosts: match any host that starts with "byse"
            embedUrl.contains("filemoon") || embedUrl.contains("moonplayer") || embedUrl.contains("//byse") -> {
                withContext(Dispatchers.IO) { FilemoonExtractor(client).videosFromUrl(url.toEmbedUrl(), "$prefix Filemoon:") }
            }

            embedUrl.contains("filelions") || embedUrl.contains("lion") -> {
                StreamWishExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$prefix FileLions:$it" })
            }

            else -> {
                UniversalExtractor(client).videosFromUrl(url, headers, prefix = prefix)
            }
        } ?: emptyList()
    }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null) {
            if (url.host != baseUrl.toHttpUrl().host && url.host !in LEGACY_HOSTS) {
                throw Exception("Unsupported url")
            }
            val type = url.pathSegments.getOrNull(0)
            val slug = url.pathSegments.getOrNull(1)?.takeIf(String::isNotEmpty)
                ?: throw Exception("Unsupported url")
            val path = when (type) {
                "ver-pelicula", "ver-serie" -> "/$type/$slug"
                "episodio" -> slug.substringBeforeLast("-temporada-", "").takeIf(String::isNotEmpty)?.let { "/ver-serie/$it" }
                else -> null
            } ?: throw Exception("Unsupported url")
            val anime = client.newCall(GET(baseUrl + path, headers)).awaitSuccess().use { response ->
                detailsParse(response).apply { this.url = path }
            }
            return AnimesPage(listOf(anime), false)
        }

        return client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::popularParse)
    }

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        return when {
            query.isNotBlank() -> {
                val url = "$baseUrl/search".toHttpUrl().newBuilder()
                    .addQueryParameter("q", query)
                    .build()
                GET(url, headers)
            }
            genreFilter.state != 0 -> GET("$baseUrl/${genreFilter.toUriPart()}/page/$page", headers)
            else -> GET("$baseUrl/peliculas/estrenos/page/$page", headers)
        }
    }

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
        val document = response.asJsoup()
        val newAnime = SAnime.create()
        val script = document.selectFirst("script:containsData({\"props\":{\"pageProps\":{)")!!.data()
        val responseJson = json.decodeFromString<AnimeEpisodesList>(script)
        if (response.request.url.toString().contains("/ver-serie/")) {
            val data = responseJson.props?.pageProps?.thisSerie
            newAnime.status = SAnime.UNKNOWN
            newAnime.title = data?.titles?.name ?: ""
            newAnime.description = data?.overview ?: ""
            newAnime.thumbnail_url = data?.images?.poster?.replace("/original/", "/w500/")
            newAnime.genre = data?.genres?.joinToString { it.name ?: "" }
            newAnime.artist = data?.cast?.acting?.firstOrNull()?.name ?: ""
            newAnime.setUrlWithoutDomain(response.request.url.toString())
        } else {
            val data = responseJson.props?.pageProps?.thisMovie
            newAnime.status = SAnime.UNKNOWN
            newAnime.title = data?.titles?.name ?: ""
            newAnime.description = data?.overview ?: ""
            newAnime.thumbnail_url = data?.images?.poster?.replace("/original/", "/w500/")
            newAnime.genre = data?.genres?.joinToString { it.name ?: "" }
            newAnime.artist = data?.cast?.acting?.firstOrNull()?.name ?: ""
            newAnime.setUrlWithoutDomain(response.request.url.toString())
        }

        return newAnime
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Tipos",
            arrayOf(
                Pair("<selecionar>", ""),
                Pair("Series", "series/estrenos"),
                Pair("Acción", "genero/accion"),
                Pair("Aventura", "genero/aventura"),
                Pair("Animación", "genero/animacion"),
                Pair("Ciencia Ficción", "genero/ciencia-ficcion"),
                Pair("Comedia", "genero/comedia"),
                Pair("Crimen", "genero/crimen"),
                Pair("Documentales", "genero/documental"),
                Pair("Drama", "genero/drama"),
                Pair("Familia", "genero/familia"),
                Pair("Fantasía", "genero/fantasia"),
                Pair("Misterio", "genero/misterio"),
                Pair("Romance", "genero/romance"),
                Pair("Suspenso", "genero/suspense"),
                Pair("Terror", "genero/terror"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
