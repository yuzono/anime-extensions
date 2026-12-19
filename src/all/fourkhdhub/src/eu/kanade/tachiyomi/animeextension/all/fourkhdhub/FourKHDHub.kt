package eu.kanade.tachiyomi.animeextension.all.fourkhdhub

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animeextension.BuildConfig
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class FourKHDHub :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = if (page == 1) baseUrl else "$baseUrl/?pagex=$page"
        return parseAnimePage(client.get(url).asJsoup())
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .apply { if (page > 1) addQueryParameter("pagex", page.toString()) }
            .build()
        return parseAnimePage(client.get(url).asJsoup())
    }

    private fun parseAnimePage(document: Document): AnimesPage {
        val hasNextPage = document.selectFirst("link[rel=next], a.pagination-item:contains(Next), a.next") != null
        return AnimesPage(parseMovieCards(document, "a.movie-card"), hasNextPage)
    }

    private fun parseMovieCards(document: Document, selector: String): List<SAnime> = document.select(selector).mapNotNull { element ->
        val img = element.selectFirst("img")
        val href = element.absUrl("href").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val cardTitle = element.selectFirst(".movie-card-title")?.text()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null

        SAnime.create().apply {
            setUrlWithoutDomain(href)
            title = cardTitle
            thumbnail_url = img?.imageUrl()
            genre = element.select(".movie-card-format").joinToString { it.text() }.ifEmpty { null }
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val response = client.get(baseUrl + anime.url)
        val pagePath = response.request.url.encodedPath
        val document = response.asJsoup()

        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, pagePath, document.pageTitle() ?: anime.title) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.pageTitle() ?: anime.title
        thumbnail_url = document.selectFirst(".poster-container img")?.imageUrl() ?: anime.thumbnail_url
        genre = document.select(".badge.badge-outline a").joinToString { it.text() }.ifEmpty { null }
        // Series pages don't say whether they are still airing
        status = if (document.episodeFiles().isEmpty() && document.movieFiles().isNotEmpty()) SAnime.COMPLETED else SAnime.UNKNOWN

        val metadata = document.select(".metadata-item").mapNotNull { item ->
            val label = item.selectFirst(".metadata-label")?.text().orEmpty()
            val value = item.selectFirst(".metadata-value")?.text().orEmpty()
            if (label.isEmpty() || value.isEmpty()) null else label to value
        }
        artist = metadata.firstOrNull { it.first.contains("Stars", ignoreCase = true) }?.second
        description = buildString {
            document.selectFirst(".content-section p.mt-4")?.text()?.let(::append)
            metadata.filterNot { it.first.contains("Stars", ignoreCase = true) }.forEach { (label, value) ->
                append("\n$label $value")
            }
        }.trim().ifEmpty { null }
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val document = client.get(baseUrl + anime.url).asJsoup()
        val related = parseMovieCards(document, ".card-grid-small a.movie-card")
        return if (related.isEmpty()) emptyList() else listOf(Related("Related", related))
    }

    private suspend fun parseEpisodes(document: Document, pagePath: String, animeTitle: String): List<SEpisode> {
        val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, PREF_SHOW_THUMBNAILS_DEFAULT)
        // Not shared: SimpleDateFormat isn't thread-safe and episode lists can be fetched concurrently
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val files = document.episodeFiles()
        if (files.isNotEmpty()) {
            val grouped = files.groupBy { it.season to it.number }
            val tmdbEpisodes = fetchTmdbEpisodes(animeTitle, grouped.keys.map { it.first.seasonNumber() }.distinct())

            return grouped.map { (key, list) ->
                val (season, number) = key
                val seasonNumber = season.seasonNumber()
                val numberText = number.toString().removeSuffix(".0")
                // A fractional episode (1.5) has no TMDB counterpart: keep the site's own name for it
                val tmdbEpisode = if (number % 1f == 0f) tmdbEpisodes[seasonNumber to number.toInt()] else null

                SEpisode.create().apply {
                    name = tmdbEpisode?.name?.let { "$season - Episode $numberText: $it" }
                        ?: "$season - ${list.first().badge.ifEmpty { "Episode $numberText" }}"
                    episode_number = number
                    url = "$pagePath?season=${URLEncoder.encode(season, "UTF-8")}&episode=$number"
                    summary = tmdbEpisode?.overview
                    preview_url = tmdbEpisode?.stillPath?.takeIf { showThumbnails }?.let { "$TMDB_IMAGE_URL$it" }
                    date_upload = dateFormat.tryParse(tmdbEpisode?.airDate)
                } to seasonNumber
            }
                .sortedWith(compareByDescending<Pair<SEpisode, Int>> { it.second }.thenByDescending { it.first.episode_number })
                .map { it.first }
        }

        if (document.movieFiles().isEmpty()) return emptyList()

        val movie = fetchTmdbId(animeTitle, isMovie = true)?.let { id ->
            tryOrNull { client.get("$TMDB_API_URL/movie/$id?api_key=$TMDB_API_KEY").parseAs<TmdbMovie>() }
        }
        return listOf(
            SEpisode.create().apply {
                name = "Movie"
                episode_number = 1f
                url = "$pagePath?movie=true"
                summary = movie?.overview?.takeIf { it.isNotBlank() }
                preview_url = (movie?.backdropPath ?: movie?.posterPath)
                    ?.takeIf { showThumbnails && it.isNotBlank() }
                    ?.let { "$TMDB_IMAGE_URL$it" }
                date_upload = dateFormat.tryParse(movie?.releaseDate)
            },
        )
    }

    private suspend fun fetchTmdbEpisodes(title: String, seasons: List<Int>): Map<Pair<Int, Int>, TmdbEpisode> {
        val tmdbId = fetchTmdbId(title, isMovie = false) ?: return emptyMap()
        return coroutineScope {
            seasons.map { season ->
                async {
                    tryOrNull {
                        client.get("$TMDB_API_URL/tv/$tmdbId/season/$season?api_key=$TMDB_API_KEY")
                            .parseAs<TmdbSeason>()
                            .episodes
                            .map { (season to it.episodeNumber) to it }
                    }.orEmpty()
                }
            }.awaitAll().flatten().toMap()
        }
    }

    private suspend fun fetchTmdbId(title: String, isMovie: Boolean): Int? = tryOrNull {
        if (TMDB_API_KEY.isBlank() || TMDB_API_KEY == "null") return@tryOrNull null
        val query = cleanTitleForTmdb(title)
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)
        val url = "$TMDB_API_URL/search/multi".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", TMDB_API_KEY)
            .addQueryParameter("query", query)
            .build()
        val type = if (isMovie) "movie" else "tv"
        val results = client.get(url).parseAs<TmdbSearchResponse>().results.filter { it.mediaType == type }
        val sameTitle = results.filter { (it.name ?: it.title).equals(query, ignoreCase = true) }
        val sameYear = { result: TmdbSearchResult -> year != null && (result.releaseDate ?: result.firstAirDate)?.startsWith(year) == true }
        (sameTitle.firstOrNull(sameYear) ?: results.firstOrNull(sameYear) ?: sameTitle.firstOrNull() ?: results.firstOrNull())?.id
    }

    private fun cleanTitleForTmdb(title: String): String = title
        .replace(YEAR_REGEX, "")
        .replace(SEASON_REGEX, "")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        val document = client.get(url.newBuilder().query(null).build()).asJsoup()

        val files = if (url.queryParameter("movie") != null) {
            document.movieFiles()
        } else {
            val season = url.queryParameter("season") ?: return emptyList()
            val number = url.queryParameter("episode")?.toFloatOrNull() ?: return emptyList()
            document.episodeFiles()
                .filter { it.season.equals(season, ignoreCase = true) && it.number == number }
                .map { it.filename to it.element }
        }

        val hosters = files.mapIndexedNotNull { index, (filename, element) ->
            val links = element.downloadLinks().ifEmpty {
                // Movie items may keep their links in a separate collapsible block
                element.selectFirst(".download-header")?.attr("data-file-id")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { document.selectFirst("#content-$it")?.downloadLinks() }
                    .orEmpty()
            }.distinct()
            if (links.isEmpty()) return@mapIndexedNotNull null

            val data = HosterData(labelSuffix(filename, element.sizeText()), links)
            val name = filename.ifEmpty { data.suffix.trim().ifEmpty { "Download ${index + 1}" } }
            Hoster(hosterName = name, internalData = data.toJsonString())
        }

        // Resolve only the preferred quality up front; the player autoplays from loaded hosters
        // and loads a lazy one when it is picked. Keep all eager when none matches.
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        if (hosters.none { qualityOf(it.hosterName) == quality }) return hosters
        return hosters.map { hoster ->
            if (qualityOf(hoster.hosterName) == quality) {
                hoster
            } else {
                Hoster(hosterName = hoster.hosterName, internalData = hoster.internalData, lazy = true)
            }
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        return coroutineScope {
            data.links.map { link ->
                async { tryOrNull { resolveVideoUrl(link, data.suffix) }.orEmpty() }
            }.awaitAll().flatten()
                // HubDrive links lead to the same HubCloud page as the file's HubCloud link
                .distinctBy { if (it.videoTitle.startsWith("HubCloud")) it.videoTitle else it.videoUrl }
        }
    }

    private suspend fun resolveVideoUrl(url: String, suffix: String, depth: Int = 0): List<Video> {
        if (depth > MAX_RESOLVE_DEPTH) return emptyList()
        val httpUrl = url.toHttpUrlOrNull() ?: return emptyList()
        val host = httpUrl.host.lowercase()
        val path = httpUrl.encodedPath.lowercase()
        return when {
            host.contains("hubcloud") || path.contains("hubcloud.php") -> resolveHubCloud(url, suffix)
            host.contains("hubdrive") -> resolveHubDrive(url, suffix, depth)
            host.contains("hubcdn") -> resolveHubCdn(url, suffix)
            host.contains("hblinks") -> resolveHblinks(url, suffix, depth)
            host.contains("pixeldrain") || host.contains("pixelserver") -> listOfNotNull(pixeldrainVideo(url, "PixelDrain$suffix"))
            host.contains("hdstream4u") || host.contains("hubstream") ->
                vidHideExtractor.videosFromUrl(url) { quality -> "VidHide - $quality$suffix" }
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".m3u8") ->
                listOf(Video(videoUrl = url, videoTitle = "Direct Link$suffix", headers = headers))
            httpUrl.queryParameter("id") != null -> {
                val redirected = getRedirectLink(url)
                if (redirected.isNotEmpty() && redirected != url) {
                    resolveVideoUrl(redirected, suffix, depth + 1)
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
    }

    private suspend fun getRedirectLink(url: String): String {
        val html = client.get(url).use { it.body.string() }
        val combined = REDIRECT_REGEX.findAll(html).joinToString("") { match ->
            match.groupValues[1].ifEmpty { match.groupValues[2] }
        }
        if (combined.isEmpty()) return ""

        val decoded = decodeBase64(rot13(decodeBase64(decodeBase64(combined))))
        val data = decoded.parseAs<RedirectData>()

        data.o?.let(::decodeBase64)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        val target = data.data?.let(::decodeBase64).orEmpty()
        val blogUrl = data.blogUrl.orEmpty()
        if (blogUrl.isBlank() || target.isBlank()) return ""

        val followUrl = blogUrl.toHttpUrl().newBuilder().addQueryParameter("re", target).build()
        return client.get(followUrl).asJsoup().text()
    }

    private suspend fun resolveHubCloud(url: String, suffix: String): List<Video> {
        val href = if (url.contains("hubcloud.php")) {
            url
        } else {
            val raw = client.get(url).asJsoup().selectFirst("#download")?.attr("href")
                ?.takeIf { it.isNotEmpty() }
                ?: return emptyList()
            if (raw.startsWith("http", ignoreCase = true)) {
                raw
            } else {
                url.toHttpUrl().resolve("/" + raw.trimStart('/'))?.toString() ?: return emptyList()
            }
        }

        val document = client.get(href).asJsoup()
        val size = document.selectFirst("i#size")?.text().orEmpty()
        val quality = document.selectFirst("div.card-header")?.text()
            ?.let { QUALITY_REGEX.find(it)?.value }
            .orEmpty()
        // The hoster's suffix already holds the quality and size when the filename gives them
        val labelExtras = buildString {
            if (quality.isNotEmpty() && qualityOf(suffix).isEmpty()) append(" [$quality]")
            if (size.isNotEmpty() && !suffix.contains('(')) append(" [$size]")
            append(suffix)
        }

        return document.select("a.btn, a[class*=btn]").mapNotNull { element ->
            val link = element.absUrl("href").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = element.ownText().lowercase()
            tryOrNull { hubCloudVideo(document, link, label, href, labelExtras) }
        }
    }

    private suspend fun hubCloudVideo(document: Document, link: String, label: String, referer: String, labelExtras: String): Video? {
        fun video(server: String, videoUrl: String) = Video(videoUrl = videoUrl, videoTitle = "HubCloud ($server)$labelExtras", headers = headers)

        suspend fun directLink() = if (link.contains("r2.cloudflarestorage.com")) link else getRedirectUrl(link, referer)

        return when {
            label.contains("fslv2") -> video("FSL Server v2", directLink())
            label.contains("fsl server") -> video("FSL Server", directLink())
            label.contains("download file") -> video("Download", getRedirectUrl(link, referer))
            label.contains("buzzserver") || label.contains("buzz server") -> {
                val buzzHeaders = headers.newBuilder().set("Referer", link).build()
                val location = noRedirectClient.get("${link.trimEnd('/')}/download", buzzHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                    .use { it.header("hx-redirect") }
                location?.takeIf { it.isNotBlank() }?.let { video("BuzzServer", it) }
            }
            label.contains("pixeldra") || label.contains("pixelserver") || label.contains("pixel server") -> {
                val realLink = PIXELDRAIN_VAR_REGEX.find(document.html())?.groupValues?.get(1) ?: link
                pixeldrainVideo(realLink, "HubCloud (Pixeldrain)$labelExtras")
            }
            label.contains("s3 server") -> video("S3 Server", directLink())
            label.contains("mega server") -> video("Mega Server", directLink())
            label.contains("pdl server") -> video("PDL Server", directLink())
            label.contains("10gbps") || label.contains("10 gbps") || label.contains("10gb") -> {
                val finalUrl = client.get(link, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                    .use { it.request.url }
                // The download can land on a dl.php wrapper page that carries the media url in its link parameter
                val mediaUrl = if (finalUrl.encodedPath.endsWith("/dl.php")) {
                    finalUrl.queryParameter("link")?.toHttpUrlOrNull()
                } else {
                    finalUrl.takeIf { it.host == "googleusercontent.com" || it.host.endsWith(".googleusercontent.com") }
                }
                mediaUrl?.let { video("10Gbps", it.toString()) }
            }
            else -> null
        }
    }

    private suspend fun resolveHubDrive(url: String, suffix: String, depth: Int): List<Video> {
        val href = client.get(url).asJsoup()
            .selectFirst(".btn.btn-primary.btn-user.btn-success1.m-1")
            ?.absUrl("href")
            ?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return if (href.contains("hubcloud", ignoreCase = true)) {
            resolveHubCloud(href, suffix)
        } else {
            resolveVideoUrl(href, suffix, depth + 1)
        }
    }

    private suspend fun resolveHubCdn(url: String, suffix: String): List<Video> {
        val document = client.get(url).asJsoup()
        val html = document.html()
        val script = document.selectFirst("script:containsData(var reurl)")?.data().orEmpty()
        val encoded = REURL_REGEX.find(script)?.groupValues?.get(1)?.substringAfter("?r=")?.takeIf { it.isNotEmpty() }
            ?: HUBCDN_PARAM_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val decoded = decodeBase64(encoded)
        val videoUrl = if (decoded.contains("link=")) decoded.substringAfterLast("link=") else decoded
        if (videoUrl.isEmpty()) return emptyList()
        return listOf(Video(videoUrl = videoUrl, videoTitle = "HubCDN$suffix", headers = headers))
    }

    private suspend fun resolveHblinks(url: String, suffix: String, depth: Int): List<Video> = client.get(url).asJsoup()
        .select("h3 a, h5 a, div.entry-content p a")
        .map { it.absUrl("href") }
        .filter { it.isNotEmpty() }
        .flatMap { tryOrNull { resolveVideoUrl(it, suffix, depth + 1) }.orEmpty() }

    private suspend fun getRedirectUrl(url: String, referer: String): String {
        val redirectHeaders = headers.newBuilder().set("Referer", referer).build()
        return tryOrNull {
            client.get(url, redirectHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
                .use { it.request.url.toString() }
        } ?: url
    }

    private fun pixeldrainVideo(url: String, title: String): Video? {
        val httpUrl = url.toHttpUrlOrNull()
        val fileId = if (httpUrl == null) {
            url.trim().takeIf { it.isNotEmpty() && '/' !in it }
        } else {
            val segments = httpUrl.pathSegments.filter { it.isNotEmpty() }
            val marker = segments.indexOfFirst { it == "u" || it == "file" }
            if (marker >= 0) segments.getOrNull(marker + 1) else segments.lastOrNull()
        } ?: return null
        return Video(videoUrl = "https://pixeldrain.com/api/file/$fileId?download", videoTitle = title, headers = headers)
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedByDescending { qualityOf(it.hosterName) == quality }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality, ignoreCase = true) }
                // The whole server name, so "FSL Server" doesn't also match "FSL Server v2"
                .thenByDescending { it.videoTitle.contains("($server)", ignoreCase = true) || it.videoTitle.startsWith(server, ignoreCase = true) },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            default = PREF_SHOW_THUMBNAILS_DEFAULT,
            title = "Show episode thumbnails",
            summary = "Fetch and display images in the episode list from TMDB.",
        )
    }

    private class EpisodeFile(
        val element: Element,
        val filename: String,
        val season: String,
        val number: Float,
        val badge: String,
    )

    private fun Document.episodeFiles(): List<EpisodeFile> = select(".episode-download-item").mapNotNull { element ->
        val filename = (element.selectFirst(".episode-file-title") ?: element.selectFirst(".file-title"))?.text().orEmpty()
        if (filename.isEmpty() || filename.endsWith(".zip", ignoreCase = true)) return@mapNotNull null

        val season = element.parents()
            .let { parents -> parents.firstOrNull { it.hasClass("season-item") } ?: parents.firstOrNull { it.hasClass("episode-item") } }
            ?.selectFirst(".episode-number")?.text()
            ?.takeIf { it.isNotEmpty() }
            ?: "S1"
        val badge = element.selectFirst(".badge-psa")?.text().orEmpty()
        val number = badge.replace("Episode-", "", ignoreCase = true).trim().toFloatOrNull()
            ?: SXXEXX_REGEX.find(filename)?.groupValues?.get(1)?.toFloatOrNull()
            ?: EPISODE_WORD_REGEX.find(filename)?.groupValues?.get(1)?.toFloatOrNull()
            ?: EPISODE_REGEX.find(filename)?.groupValues?.get(1)?.toFloatOrNull()
            ?: return@mapNotNull null

        EpisodeFile(element, filename, season, number, badge)
    }

    private fun Document.movieFiles(): List<Pair<String, Element>> = select(".download-item").mapNotNull { element ->
        val filename = (element.selectFirst(".file-title") ?: element.selectFirst(".download-header"))?.text().orEmpty()
        if (filename.endsWith(".zip", ignoreCase = true)) null else filename to element
    }

    private fun Element.downloadLinks(): List<String> = select("a[href]")
        .filterNot { link ->
            val href = link.attr("href")
            href.startsWith("javascript") || href.startsWith("#")
        }
        .map { it.absUrl("href") }
        .filter { it.isNotEmpty() }

    private fun Element.sizeText(): String = selectFirst(".badge-size")?.text()
        ?: select(".badge").firstOrNull {
            val text = it.text()
            text.contains("GB", ignoreCase = true) || text.contains("MB", ignoreCase = true)
        }?.text()
        ?: ""

    private fun Element.imageUrl(): String? = absUrl("src").ifEmpty { absUrl("data-src") }.ifEmpty { null }

    private fun Document.pageTitle(): String? = selectFirst(".page-title")?.text()?.takeIf { it.isNotEmpty() }
        ?: title().replace(" - 4KHDHub", "").takeIf { it.isNotEmpty() }

    private fun String.seasonNumber(): Int = NUMBER_REGEX.find(this)?.value?.toIntOrNull() ?: 1

    private fun qualityOf(filename: String): String = when {
        UHD_REGEX.containsMatchIn(filename) -> "4K"
        filename.contains("1080p", ignoreCase = true) -> "1080p"
        filename.contains("720p", ignoreCase = true) -> "720p"
        else -> ""
    }

    private fun labelSuffix(filename: String, sizeText: String): String {
        val quality = qualityOf(filename)
        val format = when {
            H265_REGEX.containsMatchIn(filename) -> "H.265"
            filename.contains("AV1", ignoreCase = true) -> "AV1"
            else -> "H.264"
        }
        return buildString {
            if (quality.isNotEmpty()) append(" [$quality - $format]")
            if (sizeText.isNotEmpty()) append(" ($sizeText)")
        }
    }

    private fun decodeBase64(value: String): String = try {
        String(Base64.decode(value, Base64.DEFAULT))
    } catch (_: IllegalArgumentException) {
        ""
    }

    private fun rot13(value: String): String = buildString(value.length) {
        for (c in value) {
            append(
                when (c) {
                    in 'A'..'Z' -> 'A' + (c - 'A' + 13) % 26
                    in 'a'..'z' -> 'a' + (c - 'a' + 13) % 26
                    else -> c
                },
            )
        }
    }

    private inline fun <T> tryOrNull(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TMDB_API_URL = "https://api.themoviedb.org/3"
        private const val TMDB_API_KEY = BuildConfig.TMDB_API
        private const val TMDB_IMAGE_URL = "https://image.tmdb.org/t/p/w500"

        private const val MAX_RESOLVE_DEPTH = 5

        private val REDIRECT_REGEX = Regex("""s\('o','([A-Za-z0-9+/=]+)'|ck\('_wp_http_\d+','([^']+)'""")
        private val REURL_REGEX = Regex("""reurl\s*=\s*"([^"]+)"""")
        private val HUBCDN_PARAM_REGEX = Regex("""r=([A-Za-z0-9+/=]+)""")
        private val PIXELDRAIN_VAR_REGEX = Regex("""var\s+pxl\s*=\s*"([^"]+)"""")
        private val QUALITY_REGEX = Regex("""\d{3,4}[pP]""")
        private val SXXEXX_REGEX = Regex("""(?i)\bS\d+[\s._-]*E(\d+)""")
        private val EPISODE_WORD_REGEX = Regex("""(?i)\b(?:Episode|Ep)[\s._-]*(\d+)""")
        private val EPISODE_REGEX = Regex("""(?i)[SE](\d+)""")
        private val NUMBER_REGEX = Regex("""\d+""")
        private val YEAR_REGEX = Regex("""\((\d{4})[^)]*\)""")
        private val H265_REGEX = Regex("""(?i)HEVC|x265|H\.?265""")

        // A bare S only with digits right after it, so "Ocean's 11" keeps its number
        private val SEASON_REGEX = Regex("""\b(?i:season|series)\s*\d+\b|\bS\d{1,2}\b""")

        // 2160p and cropped UHD encodes such as Apple TV's 2155p
        private val UHD_REGEX = Regex("""(?i)\b(?:2\d{3}p|4K)\b""")
        private val WHITESPACE_REGEX = Regex("""\s+""")

        private const val PREF_QUALITY_KEY = "pref_preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("4K", "1080p", "720p")

        private const val PREF_SERVER_KEY = "pref_preferred_server"
        private const val PREF_SERVER_DEFAULT = "FSL Server"
        private val SERVERS = listOf("FSL Server", "Download", "BuzzServer", "Pixeldrain", "S3 Server", "Mega Server", "PDL Server", "10Gbps")

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_SHOW_THUMBNAILS_DEFAULT = true
    }
}
