package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.security.MessageDigest

/** Workupload gates file pages behind a SHA-256 puzzle, then serves the file from its API. */
class WorkuploadExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun videosFromUrl(url: String, title: String): List<Video> {
        val httpUrl = url.toHttpUrl()
        // An archive link downloads its files as one .zip
        if (httpUrl.pathSegments.first() == "archive") return emptyList()
        val id = httpUrl.pathSegments.getOrNull(1) ?: return emptyList()

        var document = client.get(url, headers).use { it.body.string() }
        if (isChallenge(document)) {
            if (!solveChallenge()) return emptyList()
            document = client.get(url, headers).use { it.body.string() }
            if (isChallenge(document)) return emptyList()
        }

        // The download link has no file name, so the page has to tell what it is
        if (ARCHIVE_REGEX.containsMatchIn(Jsoup.parse(document).title())) return emptyList()

        val download = client.get("$BASE_URL/api/file/getDownloadServer/$id", headers)
            .parseAs<DownloadDto>()
            .data
            ?.url
            ?.takeIf { it.startsWith("http") }
            ?: return emptyList()
        // The file is only served to the session that opened its page; the player has no cookies of its own.
        val cookies = client.cookieJar.loadForRequest(download.toHttpUrl()).joinToString("; ") { "${it.name}=${it.value}" }
        val videoHeaders = headers.newBuilder()
            .set("Cookie", cookies)
            .set("Referer", url)
            .build()
        return listOf(Video(videoUrl = download, videoTitle = title, headers = videoHeaders))
    }

    private fun isChallenge(html: String) = "Checking that you are not a robot" in html || """url: "/puzzle"""" in html

    private suspend fun solveChallenge(): Boolean {
        val puzzle = client.get("$BASE_URL/puzzle", headers).parseAs<PuzzleDto>().data ?: return false
        if (puzzle.puzzle.isEmpty() || puzzle.find.isEmpty() || puzzle.range <= 0 || puzzle.range > MAX_RANGE) return false
        val remaining = puzzle.find.toMutableSet()
        val solved = mutableListOf<Int>()
        val digest = MessageDigest.getInstance("SHA-256")
        for (i in 0 until puzzle.range) {
            val hash = digest.digest((puzzle.puzzle + i).toByteArray()).joinToString("") { "%02x".format(it) }
            digest.reset()
            if (remaining.remove(hash)) {
                solved += i
                if (remaining.isEmpty()) break
            }
        }
        if (remaining.isNotEmpty()) return false
        val body = FormBody.Builder().add("captcha", solved.joinToString(" ") + " ").build()
        return client.post("$BASE_URL/captcha", headers, body, ensureSuccess = false).use { it.isSuccessful }
    }

    @Serializable
    private class PuzzleDto(
        val data: PuzzleData? = null,
    )

    @Serializable
    private class PuzzleData(
        val puzzle: String = "",
        val range: Int = 0,
        val find: List<String> = emptyList(),
    )

    @Serializable
    private class DownloadDto(
        val data: DownloadData? = null,
    )

    @Serializable
    private class DownloadData(
        val url: String? = null,
    )

    companion object {
        private const val BASE_URL = "https://workupload.com"
        private const val MAX_RANGE = 100_000

        // Only as the last extension: episode.rar.mp4 is a video
        private val ARCHIVE_REGEX = Regex("""\.(?:zip|rar|7z)(?!\.?\w)""", RegexOption.IGNORE_CASE)
    }
}
