package eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri

import android.util.Base64
import aniyomi.lib.abyssextractor.AbyssExtractor
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.rumbleextractor.RumbleExtractor
import aniyomi.lib.sibnetextractor.SibnetExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import aniyomi.lib.vkextractor.VkExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.CountryFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.GenresFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.NetworkFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.OrderFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.StatusFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.StudioFilter
import eu.kanade.tachiyomi.animeextension.tr.asyaanimeleri.AsyaAnimeleriFilters.TypeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStreamFilters
import keiyoushi.annotation.Source
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AsyaAnimeleri : AnimeStream() {
    override val animeListUrl = "$baseUrl/series"

    override val dateFormatter by lazy {
        SimpleDateFormat("MMMM dd, yyyy", Locale("tr"))
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(ShittyProtectionInterceptor(network.client))

    // =============================== Search ===============================
    override fun searchAnimeUrl(page: Int, query: String, filters: AnimeFilterList): String {
        val params = AsyaAnimeleriFilters.getSearchParameters(filters)
        return if (query.isNotEmpty()) {
            textSearchUrl(page, query)
        } else {
            val additional = params.run { listOf(genres, studios, countries, networks) }
                .filter(String::isNotBlank)
                .joinToString("&")

            val url = "$animeListUrl/?$additional".toHttpUrl().newBuilder()
                .addQueryParameter("page", "$page")
                .addIfNotBlank("status", params.status)
                .addIfNotBlank("type", params.type)
                .addIfNotBlank("order", params.order)
                .build()

            url.toString()
        }
    }

    // ============================== Filters ===============================
    override val filtersSelector = "div.filter.dropdown > ul"

    override fun getFilterList(): AnimeFilterList = if (AnimeStreamFilters.filterInitialized()) {
        AnimeFilterList(
            GenresFilter("Tür"),
            StudioFilter("Stüdyo"),
            CountryFilter("Ülke"),
            NetworkFilter("Ağ"),
            AnimeFilter.Separator(),
            StatusFilter("Durum"),
            TypeFilter("Tip"),
            OrderFilter("Sirala"),
        )
    } else {
        AnimeFilterList(AnimeFilter.Header(filtersMissingWarning))
    }

    // =========================== Anime Details ============================
    override val animeStatusText = "Durum"
    override val animeArtistText = "Stüdyo"

    override fun parseStatus(statusString: String?): Int = when (statusString?.trim()?.lowercase()) {
        "tamamlandı" -> SAnime.COMPLETED
        "devam ediyor" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    override val episodePrefix = "Bölüm"

    // Some episodes bundle several, such as "1-5"
    override fun getEpisodeNumber(epNum: String) = EPISODE_NUMBER_REGEX.find(epNum)?.value?.toFloatOrNull() ?: 0F

    // ============================ Video Links =============================
    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p", "144p")

    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val rumbleExtractor by lazy { RumbleExtractor(playlistClient, headers) }
    private val sibnetExtractor by lazy { SibnetExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(playlistClient, headers) }
    private val vkExtractor by lazy { VkExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }

    // PlaylistUtils lists an error page as a video, as for deleted uploads. This has to be the outermost
    // interceptor so the app's own still see the failed responses
    private val playlistClient by lazy {
        client.newBuilder().apply {
            interceptors().add(
                0,
                Interceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (!response.isSuccessful) {
                        response.close()
                        throw IOException("HTTP ${response.code}: ${chain.request().url}")
                    }
                    response
                },
            )
        }.build()
    }

    // GoogleDriveExtractor also returns a video for deleted or blocked files, so stop at their error page
    private val googleDriveExtractor by lazy {
        val driveClient = client.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val isHtml = response.header("Content-Type").orEmpty().startsWith("text/html")
            if (isHtml && DRIVE_DOWNLOAD_PAGE !in response.peekBody(DRIVE_PEEK_BYTES).string()) {
                response.close()
                throw IOException("Google Drive file unavailable (HTTP ${response.code})")
            }
            response
        }.build()
        GoogleDriveExtractor(driveClient, headers)
    }

    // Some servers hold the bare embed url instead of an iframe
    override suspend fun getHosterUrl(encodedData: String): String {
        val embed = if (encodedData.startsWith("http")) encodedData else String(Base64.decode(encodedData, Base64.DEFAULT))
        return embed.trim().toHttpUrlOrNull()?.toString() ?: super.getHosterUrl(encodedData)
    }

    // The server names are free text ("GDRİVE", "GD", "Stream"...), so match the embed's host instead
    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val httpUrl = url.toHttpUrlOrNull() ?: return emptyList()
        val host = httpUrl.host
        return when {
            FireplayerExtractor.isFireplayerUrl(url) -> fireplayerExtractor.videosFromUrl(url, "$baseUrl/", "VIP - ")

            host.isAny("vk.com", "vk.ru", "vkvideo.ru") -> vkExtractor.videosFromUrl(url, "VK - ")

            host.isAny("ok.ru") -> okruExtractor.videosFromUrl(url)

            host.isAny("sibnet.ru") -> sibnetExtractor.videosFromUrl(url)

            host.isAny("drive.google.com") -> {
                val id = DRIVE_ID_REGEX.find(httpUrl.encodedPath)?.groupValues?.get(1)
                    ?: httpUrl.queryParameter("id")
                    ?: return emptyList()
                googleDriveExtractor.videosFromUrl(id, "Google Drive")
            }

            host.isAny("voe.sx") -> voeExtractor.videosFromUrl(url)

            host.startsWith("vidmoly.") -> vidMolyExtractor.videosFromUrl(url)

            host.isAny("dailymotion.com") -> dailymotionExtractor.videosFromUrl(url)

            host.isAny("rumble.com") -> rumbleExtractor.videosFromUrl(url, "Rumble -")

            // AbyssExtractor does not know short.ink, but its ids open on the same player
            host == "short.ink" -> abyssExtractor.videosFromUrl(httpUrl.newBuilder().host("short.icu").build().toString())

            AbyssExtractor.isAbyssHost(host) -> abyssExtractor.videosFromUrl(url)

            "dood" in host || host.isAny("dsvplay.com", "playmogo.com") -> doodExtractor.videosFromUrl(url)

            else -> emptyList()
        }
    }

    // Stable, unlike the theme's: VoeExtractor lists its MP4 first because its HLS streams can't seek
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.videoSortPref
        return sortedByDescending { it.videoTitle.contains(quality, true) }
    }

    private fun String.isAny(vararg domains: String) = domains.any { this == it || endsWith(".$it") }

    // ============================= Utilities ==============================
    private fun HttpUrl.Builder.addIfNotBlank(query: String, value: String) = apply {
        if (value.isNotBlank()) {
            addQueryParameter(query, value)
        }
    }

    // Overriding to prevent removing the ?resize part.
    // Without it, some images simply don't load (????)
    // Turkish source moment. That's why i prefer greeks.
    override fun Element.getImageUrl(): String? = when {
        hasAttr("data-src") -> attr("abs:data-src")
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
        else -> attr("abs:src")
    }

    companion object {
        private val EPISODE_NUMBER_REGEX = Regex("""^\d+(?:\.\d+)?""")
        private val DRIVE_ID_REGEX = Regex("""/d/([\w-]+)""")
        private const val DRIVE_DOWNLOAD_PAGE = "uc-name-size"
        private const val DRIVE_PEEK_BYTES = 256 * 1024L
    }
}
