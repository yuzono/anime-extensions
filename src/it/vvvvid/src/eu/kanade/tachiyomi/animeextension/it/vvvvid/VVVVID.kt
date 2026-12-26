package eu.kanade.tachiyomi.animeextension.it.vvvvid

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

@Source
abstract class VVVVID :
    AniSource(),
    ConfigurableAnimeSource {

    @Volatile
    private var connId = ""

    @Volatile
    private var sessionId = ""

    private val loginMutex = Mutex()

    private var currentPrimaryPage = "anime"
    private var popularChannelId = ""
    private var latestChannelId = ""

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient() = addCookie {
        if (sessionId.isEmpty()) emptyList() else listOf("JSESSIONID" to sessionId)
    }

    private val apiHeaders: Headers
        get() = headers.newBuilder()
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .add("Accept-Language", "en-US,en;q=0.5")
            .add("Referer", "$baseUrl/")
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

    private suspend fun ensureConnId() {
        if (connId.isNotEmpty()) return
        loginMutex.withLock {
            if (connId.isEmpty()) getConnId()
        }
    }

    private suspend fun getConnId() {
        val headers = headers.newBuilder()
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .add("Accept-Language", "en-US,en;q=0.5")
            .add("Content-Type", "application/json")
            .add("Origin", baseUrl)
            .add("Referer", "$baseUrl/channel/0/you")
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        val body = LoginRequest(
            action = "login",
            email = "",
            password = "",
            facebookParams = "",
            isIframe = false,
            mobile = false,
            hls = true,
            dash = true,
            flash = false,
            webm = true,
            wvMp4 = true,
            wvWebm = true,
            prMp4 = false,
            prWebm = false,
            fpMp4 = false,
            deviceIdSeed = getRandomIntString(),
        ).toJsonRequestBody()

        val response = client.post("$baseUrl/user/login", headers, body, ensureSuccess = false)
        if (response.code != 200) {
            response.close()
            error("Failed to log in")
        }
        val parsed = response.parseAs<LoginResponse>()

        // sessionId first: connId being set is what tells other callers the login is done
        sessionId = parsed.data.sessionId
        connId = parsed.data.conn_id
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        ensureConnId()

        if (page == 1) {
            updateFilters("anime", "Popolari")?.let { popularChannelId = it }
        }

        return getAnimePage("$baseUrl/vvvvid/ondemand/anime/channel/${popularChannelId}${if (page == 1) "/last" else ""}?conn_id=$connId")
    }

    private suspend fun getAnimePage(pageUrl: String): AnimesPage {
        val parsed = client.get(pageUrl, apiHeaders).parseAs<AnimesResponse>()

        val animesList = parsed.data.map { ani ->
            SAnime.create().apply {
                title = ani.title
                thumbnail_url = ani.thumbnail
                url = ani.show_id.toString()
            }
        }

        return AnimesPage(animesList, animesList.size == 15)
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        ensureConnId()

        if (page == 1) {
            updateFilters("anime", "Nuove")?.let { latestChannelId = it }
        }

        return getAnimePage("$baseUrl/vvvvid/ondemand/anime/channel/${latestChannelId}${if (page == 1) "/last" else ""}?conn_id=$connId")
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        ensureConnId()

        if (query.isNotEmpty()) {
            error("Ricerca non disponibile")
        }

        var filterStringFinal = ""
        var filterCounter = 0

        for (filter in filters) {
            when (filter) {
                is PrimaryPageFilter -> {
                    if (filter.selectedValue() != currentPrimaryPage) {
                        currentPrimaryPage = filter.selectedValue()
                        updateFilters(currentPrimaryPage)
                        throw Exception("Apri Filtri e premi reset per reimpostare i filtri")
                    }
                }

                is SubPageFilter -> {
                    var filterString = filter.selectedValue()
                    if (filterString.isNotEmpty()) {
                        filterStringFinal = "$filterString${if (page == 1) "/last" else ""}"
                        filterCounter++
                    }
                }

                is GenreFilter -> {
                    var filterString = filter.selectedValue()
                    if (filterString.isNotEmpty()) {
                        val (channelId, value) = filterString.split(",")
                        filterStringFinal = "$channelId${if (page == 1) "/last" else ""}?category=$value"
                        filterCounter++
                    }
                }

                is AZFilter -> {
                    var filterString = filter.selectedValue()
                    if (filterString.isNotEmpty()) {
                        val (channelId, value) = filterString.split(",")
                        filterStringFinal = "$channelId${if (page == 1) "/last" else ""}?filter=$value"
                        filterCounter++
                    }
                }

                else -> {}
            }
        }

        if (filterCounter != 1) {
            throw Exception("Seleziona solo un sottotipo")
        }

        val url = "$baseUrl/vvvvid/ondemand/$currentPrimaryPage/channel/$filterStringFinal".toHttpUrl()
            .newBuilder()
            .addQueryParameter("conn_id", connId)
            .build()
            .toString()

        return getAnimePage(url)
    }

    // ============================== Filters ===============================

    private open class SelectFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
        defaultValue: String? = null,
    ) : AnimeFilter.Select<String>(
        displayName,
        vals.map { it.first }.toTypedArray(),
        vals.indexOfFirst { it.second == defaultValue }.takeIf { it != -1 } ?: 0,
    ) {
        fun selectedValue(): String = vals[state].second
    }

    private class PrimaryPageFilter(defaultOrder: String? = null) :
        SelectFilter(
            "Seleziona la pagina principale",
            arrayOf(
                Pair("Anime", "anime"),
                Pair("Film", "film"),
                Pair("Serie TV", "series"),
                Pair("Show", "show"),
                Pair("Kids", "kids"),
                // Pair("Sala VVVVID (Sperimentale)", "tvod"),
            ),
            defaultOrder,
        )

    override fun getFilterList(): AnimeFilterList {
        val filters = mutableListOf<AnimeFilter<*>>(
            AnimeFilter.Header("Dopo aver modificato la pagina principale,"),
            AnimeFilter.Header("premere filtro per aggiornare i filtri"),
            PrimaryPageFilter(currentPrimaryPage),
            AnimeFilter.Separator(),
            AnimeFilter.Header("Sottotipo (selezionane uno)"),
            SubPageFilter(getSubPageList()),
            GenreFilter(getGenreList()),
            AZFilter(getAZList()),
        )

        return AnimeFilterList(filters)
    }

    // Mutable filters

    private class SubPageFilter(values: Array<Pair<String, String>>, defaultOrder: String? = null) :
        SelectFilter(
            "Seleziona la sottopagina",
            values,
            defaultOrder,
        )

    private var subPageList: Array<Pair<String, String>>? = null

    private fun getSubPageList(): Array<Pair<String, String>> = subPageList ?: arrayOf(
        Pair("Premere reset per aggiornare i filtri", ""),
    )

    private class GenreFilter(values: Array<Pair<String, String>>) :
        SelectFilter(
            "Generi",
            values,
        )

    private var genreList: Array<Pair<String, String>>? = null

    private fun getGenreList(): Array<Pair<String, String>> = genreList ?: arrayOf(
        Pair("Premere reset per aggiornare i filtri", ""),
    )

    private class AZFilter(values: Array<Pair<String, String>>) :
        SelectFilter(
            "A - Z",
            values,
        )

    private var azList: Array<Pair<String, String>>? = null

    private fun getAZList(): Array<Pair<String, String>> = azList ?: arrayOf(
        Pair("Premere reset per aggiornare i filtri", ""),
    )

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime) = "$baseUrl/show/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode) = "$baseUrl/show/${episode.url.parseAs<LinkData>().show_id}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (fetchDetails || fetchEpisodes) ensureConnId()

        return SAnimeUpdate(
            anime = if (fetchDetails) fetchAnimeDetails(anime) else anime,
            episodes = if (fetchEpisodes) fetchEpisodeList(anime) else episodes,
        )
    }

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime {
        val detailsJson = client.get("$baseUrl/vvvvid/ondemand/${anime.url}/info/?conn_id=$connId", apiHeaders)
            .parseAs<InfoResponse>().data

        return SAnime.create().apply {
            url = anime.url
            title = detailsJson.title
            status = SAnime.UNKNOWN
            genre = detailsJson.show_genres?.joinToString(", ") ?: ""
            description = buildString {
                append(detailsJson.description)
                append("\n\nAnno pubblicato: ${detailsJson.date_published}")
                append("\n${detailsJson.additional_info.split(" | ").joinToString("\n")}")
            }
        }
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> {
        val animeJson = client.get("$baseUrl/vvvvid/ondemand/${anime.url}/seasons/?conn_id=$connId", apiHeaders)
            .parseAs<SeasonsResponse>()
        val episodeList = mutableListOf<SEpisode>()
        val subDub = preferences.getString(PREF_SUB_KEY, PREF_SUB_DEFAULT)!!

        var counter = 1
        animeJson.data.forEach {
            val prefix = if (it.name.lowercase().contains("in italiano")) {
                if (subDub == "sub") return@forEach
                "(Dub) Episodi "
            } else if (it.name.lowercase().contains("in giapponese")) {
                if (subDub == "dub") return@forEach
                "(Sub) Episodi "
            } else {
                "${it.name} "
            }

            it.episodes.forEach { ep ->
                episodeList.add(
                    SEpisode.create().apply {
                        name = "$prefix${ep.number} ${ep.title}"
                        episode_number = counter.toFloat()
                        url = LinkData(it.show_id, ep.season_id, ep.video_id).toJsonString()
                    },
                )
                counter++
            }
        }

        return episodeList.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        ensureConnId()

        val mediaId = episode.url.parseAs<LinkData>()

        val videoJson = client.get(
            "$baseUrl/vvvvid/ondemand/${mediaId.show_id}/season/${mediaId.season_id}?video_id=${mediaId.video_id}&conn_id=$connId",
            apiHeaders,
        ).parseAs<VideosResponse>()
        val videoList = mutableListOf<Video>()

        val video = videoJson.data.first {
            it.video_id == mediaId.video_id
        }

        val realUrl = realUrl(video.embed_info)

        when {
            realUrl.endsWith(".mpd") -> {
                videoList.add(videoFromDash(realUrl, "HD"))

                if (video.embed_info_sd != null) {
                    val realUrl = realUrl(video.embed_info_sd)
                    videoList.add(videoFromDash(realUrl, "SD"))
                }
            }
        }

        return videoList.toHosterList()
    }

    // ============================= Utilities ==============================

    /** Refreshes the filter lists and returns the id of the [setId] channel, if found. */
    private suspend fun updateFilters(channelName: String, setId: String = ""): String? {
        val channelsJson = client.get("$baseUrl/vvvvid/ondemand/$channelName/channels?conn_id=$connId")
            .parseAs<ChannelsResponse>()

        var channelId: String? = null

        val subPages = mutableListOf<Pair<String, String>>()
        subPages.add(Pair("Nessuno", ""))

        val genrePages = mutableListOf<Pair<String, String>>()
        genrePages.add(Pair("Nessuno", ""))

        val azPages = mutableListOf<Pair<String, String>>()
        azPages.add(Pair("Nessuno", ""))

        for (it in channelsJson.data) {
            when (it.name) {
                "In Evidenza" -> {
                    subPages.add(Pair(it.name, it.id.toString()))
                }

                "Popolari" -> {
                    if (setId == "Popolari") {
                        channelId = it.id.toString()
                    }
                    subPages.add(Pair(it.name, it.id.toString()))
                }

                "Nuove uscite" -> {
                    if (setId == "Nuove") {
                        channelId = it.id.toString()
                    }
                    subPages.add(Pair(it.name, it.id.toString()))
                }

                "Generi" -> {
                    genrePages.addAll(
                        it.category!!.map { t ->
                            Pair(t.name, "${it.id},${t.id}")
                        },
                    )
                }

                "A - Z" -> {
                    azPages.addAll(
                        it.filter!!.filter { s -> s[0].isLetter() }.map { t ->
                            Pair(t.uppercase(), "${it.id},$t")
                        },
                    )
                }
            }
        }

        subPageList = subPages.toTypedArray()
        genreList = genrePages.toTypedArray()
        azList = azPages.toTypedArray()

        return channelId
    }

    private suspend fun videoFromDash(url: String, name: String): Video {
        val dashHeaders = headers.newBuilder()
            .add("Accept", "*/*")
            .add("Accept-Language", "en-US,en;q=0.5")
            .add("Origin", baseUrl)
            .add("Referer", "$baseUrl/")
            .build()

        val dashContents = client.get(url, dashHeaders).use { it.body.string() }

        val baseVideoUrl = url.substringBeforeLast("/")
        val videoUrl = dashContents.substringAfter("mimeType=\"video").substringBefore("</BaseURL>").substringAfter("<BaseURL>")
        val audioUrl = dashContents.substringAfter("mimeType=\"audio").substringBefore("</BaseURL>").substringAfter("<BaseURL>")

        val audioTracks = mutableListOf<Track>()
        audioTracks.add(Track("$baseVideoUrl/$audioUrl", "Audio"))

        return Video(
            videoUrl = "$baseVideoUrl/$videoUrl",
            videoTitle = name,
            headers = headers,
            audioTracks = audioTracks,
        )
    }

    private fun getRandomIntString(): String {
        val allowedChars = '0'..'9'
        return (1..16)
            .map { allowedChars.random() }
            .joinToString("")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return this.sortedWith(
            compareBy { it.videoTitle.contains(quality) },
        ).reversed()
    }

    private fun f(m: List<Int>): List<Int> {
        val l = mutableListOf<Int>()
        var o = 0
        var b = false
        val mSize = m.size

        while (!b && o < mSize) {
            var n = m[o] shl 2
            o++
            var k = -1
            var j = -1

            if (o < mSize) {
                n += m[o] shr 4
                o++

                if (o < mSize) {
                    k = (m[o - 1] shl 4) and 255
                    k += m[o] shr 2
                    o++

                    if (o < mSize) {
                        j = (m[o - 1] shl 6) and 255
                        j += m[o]
                        o++
                    } else {
                        b = true
                    }
                } else {
                    b = true
                }
            } else {
                b = true
            }

            l.add(n)

            if (k != -1) {
                l.add(k)
            }

            if (j != -1) {
                l.add(j)
            }
        }

        return l
    }

    private fun realUrl(h: String): String {
        val g = "MNOPIJKL89+/4567UVWXQRSTEFGHABCDcdefYZabstuvopqr0123wxyzklmnghij"

        val c = mutableListOf<Int>()
        h.forEach {
            c.add(g.indexOf(it))
        }

        val cSize = c.size
        for (e in cSize * 2 - 1 downTo 0) {
            val a = c[e % cSize] xor c[(e + 1) % cSize]
            c[e % cSize] = a
        }

        val newC = f(c)
        var d = ""
        newC.forEach { e ->
            d += e.toChar()
        }

        return d
    }

    companion object {
        private const val PREF_SUB_KEY = "preferred_sub"
        private const val PREF_SUB_DEFAULT = "none"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "HD"
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SUB_KEY
            title = "Preferenza sub/dub"
            entries = arrayOf("Nessuno", "Sub", "Dub")
            entryValues = arrayOf("none", "sub", "dub")
            setDefaultValue(PREF_SUB_DEFAULT)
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
            title = "Qualità preferita"
            entries = arrayOf("HD", "SD")
            entryValues = arrayOf("HD", "SD")
            setDefaultValue(PREF_QUALITY_DEFAULT)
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
