package eu.kanade.tachiyomi.animeextension.de.filmpalast.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.bodyString
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient

class VixeoExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    // The player keeps its stream url as reversed, hex-encoded text split by `|`.
    private val encodedUrlRegex = Regex("""'((?:[0-9a-f]{2})+(?:\|(?:[0-9a-f]{2})+){3,})'""")

    suspend fun videosFromUrl(url: String): List<Video> {
        // The stream url expires, so the page must not come from the cache.
        val page = client.get(url, headers, CacheControl.FORCE_NETWORK).bodyString()
        val encoded = encodedUrlRegex.find(page)?.groupValues?.get(1) ?: return emptyList()
        val videoUrl = encoded.replace("|", "")
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
            .toString(Charsets.UTF_8)
            .reversed()
            .takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return emptyList()

        val referer = url.substringBefore("/e/") + "/"
        return if (".m3u8" in videoUrl) {
            playlistUtils.extractFromHls(videoUrl, referer = referer, videoNameGen = { "Vixeo - $it" })
        } else {
            listOf(
                Video(
                    videoUrl = videoUrl,
                    videoTitle = "Vixeo",
                    headers = headers.newBuilder().set("Referer", referer).build(),
                ),
            )
        }
    }
}
