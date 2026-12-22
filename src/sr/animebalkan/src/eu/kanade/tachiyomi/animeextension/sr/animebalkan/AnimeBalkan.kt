package eu.kanade.tachiyomi.animeextension.sr.animebalkan

import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import eu.kanade.tachiyomi.animeextension.sr.animebalkan.extractors.MailRuExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class AnimeBalkan : AnimeStream() {
    override val animeListUrl = "$baseUrl/animesaprevodom"

    override val dateFormatter by lazy {
        SimpleDateFormat("MMMM d, yyyy", Locale("bs")) // YES, Bosnian
    }

    // ============================ Video Links =============================
    override suspend fun getHosterUrl(hoster: Hoster): String {
        if (hoster.hosterName.contains("Server AB")) {
            return hoster.internalData
        }

        return super.getHosterUrl(hoster)
    }

    private val gdriveExtractor by lazy { GoogleDriveExtractor(client, headers) }
    private val mailruExtractor by lazy { MailRuExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        return when {
            "Server OK" in name || "ok.ru" in url -> okruExtractor.videosFromUrl(url)

            "Server Ru" in name || "mail.ru" in url -> mailruExtractor.videosFromUrl(url)

            "Server GD" in name || "google.com" in url -> {
                val httpUrl = url.toHttpUrlOrNull() ?: return emptyList()
                // Either /file/d/<id>/preview or uc?id=<id> and open?id=<id>
                val id = httpUrl.pathSegments.dropWhile { it != "d" }.getOrNull(1)
                    ?: httpUrl.queryParameter("id")
                if (id.isNullOrEmpty()) return emptyList()
                gdriveExtractor.videosFromUrl(id)
            }

            "Server AB" in name && baseUrl in url -> {
                val doc = client.get(url).useAsJsoup()
                val videoUrl = doc.selectFirst("source")?.attr("src")
                    ?: return emptyList()
                listOf(Video(videoUrl = videoUrl, videoTitle = "Server AB - Default"))
            }

            else -> emptyList()
        }
    }

    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p")
}
