package eu.kanade.tachiyomi.animeextension.en.animenosub

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.animeextension.en.animenosub.extractors.VtubeExtractor
import eu.kanade.tachiyomi.animeextension.en.animenosub.extractors.WolfstreamExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Element

@Source
abstract class Animenosub : AnimeStream() {
    // ============================== Episodes ==============================
    override fun getEpisodeName(element: Element, epNum: String): String = element.selectFirst("div.epl-title")?.text()
        ?.takeIf { !it.contains("Episode $epNum", true) }
        .let {
            listOfNotNull(
                "Ep. $epNum",
                it,
            ).joinToString(" ")
        }

    // ============================ Video Links =============================

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val prefix = "$name - "
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        return when {
            // Byse is Filemoon's platform; its host rotates, so match the brand prefix
            host.startsWith("byse") || listOf("filemoon", "fmoon", "moonembed").any(host::contains) -> {
                withContext(Dispatchers.IO) {
                    filemoonExtractor.videosFromUrl(url.toEmbedUrl(), prefix, headers, "$baseUrl/")
                }
            }
            url.contains("vidmoly") -> {
                VidMolyExtractor(client, headers).videosFromUrl(url, prefix.trim())
            }
            listOf(
                "streamwish",
                "swdyu",
            ).any(url::contains) -> {
                val wishHeaders = headers.newBuilder()
                    .set("Referer", "$baseUrl/")
                    .build()
                StreamWishExtractor(client, wishHeaders).videosFromUrl(url, prefix)
            }
            listOf(
                "vtbe",
                "vtube",
            ).any(url::contains) -> {
                VtubeExtractor(client, headers).videosFromUrl(url, baseUrl, prefix)
            }
            url.contains("wolfstream") -> {
                WolfstreamExtractor(client).videosFromUrl(url, prefix)
            }
            else -> emptyList()
        }
    }

    private val filemoonExtractor by lazy { FilemoonExtractor(client) }

    // A Byse download page (/d/<id>) has the same id as its embed (/e/<id>)
    private fun String.toEmbedUrl(): String {
        val url = toHttpUrlOrNull() ?: return this
        if (url.pathSegments.firstOrNull() != "d") return this
        return url.newBuilder().setPathSegment(0, "e").build().toString()
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen) // Quality preferences

        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = PREF_TYPE_TITLE,
            entries = PREF_TYPE_VALUES,
            entryValues = PREF_TYPE_VALUES,
            default = PREF_TYPE_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = PREF_SERVER_TITLE,
            entries = PREF_SERVER_VALUES,
            entryValues = PREF_SERVER_VALUES,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
    }

    // ============================= Utilities ==============================
    private val SharedPreferences.typePref by preferences.delegate(PREF_TYPE_KEY, PREF_TYPE_DEFAULT)
    private val SharedPreferences.serverPref by preferences.delegate(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.videoSortPref
        val type = preferences.typePref
        val server = preferences.serverPref
        return sortedWith(
            compareBy(
                { it.videoTitle.contains(type, ignoreCase = true) },
                { it.videoTitle.contains(quality, ignoreCase = true) },
                { it.videoTitle.contains(server, ignoreCase = true) },
            ),
        ).reversed()
    }

    companion object {
        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_TITLE = "Preferred Video Type"
        private const val PREF_TYPE_DEFAULT = "SUB"
        private val PREF_TYPE_VALUES = listOf("SUB", "RAW")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_TITLE = "Preferred Video Server"
        private const val PREF_SERVER_DEFAULT = "Moon"
        private val PREF_SERVER_VALUES = listOf(
            "Moon",
            "StreamWish",
            "VidMoly",
            "Vtube",
            "WolfStream",
        )
    }
}
