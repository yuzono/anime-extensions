package eu.kanade.tachiyomi.animeextension.en.kayoanime

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.formatBytes
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Lists and plays the files of a Google Drive index (a Cloudflare worker serving a Drive folder). */
class DriveIndexExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun getEpisodesFromIndex(indexUrl: String, path: String, trimName: Boolean): List<SEpisode> {
        val episodeList = mutableListOf<SEpisode>()
        val basePathCounter = indexUrl.toHttpUrl().pathSegments.size

        suspend fun traverseDirectory(url: String, depth: Int) {
            if (depth > MAX_DEPTH) return
            val origin = url.toHttpUrl().let { "${it.scheme}://${it.host}" }
            val listHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .set("Origin", origin)
                .set("Referer", url)
                .build()

            var pageToken: String? = ""
            var pageIndex = 0
            while (pageToken != null) {
                val body = IndexRequestDto(pageToken = pageToken, pageIndex = pageIndex, password = "", id = "", type = "folder").toJsonRequestBody()
                val parsed = client.post(url, listHeaders, body).parseAs<IndexResponseDto> { it.decodeListing() }

                parsed.data?.files.orEmpty().forEach { item ->
                    if (item.mimeType.endsWith("folder")) {
                        traverseDirectory(joinUrl(url, item.name) + "/", depth + 1)
                    }
                    if (item.mimeType.startsWith("video/")) {
                        val epUrl = joinUrl(url, item.name)
                        val paths = epUrl.toHttpUrl().pathSegments

                        val season = if (paths.size == basePathCounter) "" else paths[basePathCounter - 1]
                        val seasonInfo = SEASON_INFO_REGEX.find(season)?.let { "${it.groupValues[1]} • " } ?: ""
                        val extraInfo = if (paths.size > basePathCounter) {
                            "/$path/" + paths.subList(basePathCounter - 1, paths.size - 1).joinToString("/") { it.trimInfo() }
                        } else {
                            "/$path"
                        }
                        val size = item.size?.toLongOrNull()?.formatBytes().orEmpty()

                        episodeList.add(
                            SEpisode.create().apply {
                                name = if (trimName) item.name.trimInfo() else item.name
                                this.url = epUrl
                                scanlator = "$size • $seasonInfo$extraInfo"
                                episode_number = (episodeList.size + 1).toFloat()
                            },
                        )
                    }
                }

                pageToken = parsed.nextPageToken
                pageIndex++
            }
        }

        traverseDirectory(indexUrl, 0)
        return episodeList
    }

    suspend fun videosFromUrl(url: String): List<Video> {
        // The index page says whether files are served from another domain
        val script = client.get("$url?a=view", headers, ensureSuccess = false).use { response ->
            response.asJsoup().let { doc ->
                doc.selectFirst("script:containsData(videodomain)")?.data()
                    ?: doc.selectFirst("script:containsData(downloaddomain)")?.data()
            }
        }

        val domain = when {
            script == null || script.contains("\"second_domain_for_dl\":false") -> ""
            script.contains("videodomain", true) -> script.substringAfter("\"videodomain\":\"").substringBefore("\"")
            else -> script.substringAfter("\"downloaddomain\":\"").substringBefore("\"")
        }
        val videoUrl = if (domain.isBlank()) url else domain.removeSuffix("/") + url.toHttpUrl().encodedPath

        return listOf(Video(videoUrl = videoUrl, videoTitle = "Video", headers = headers))
    }

    // Older index versions send the listing reversed and base64-encoded with padding on both ends
    private fun String.decodeListing(): String = if (trimStart().startsWith("{")) {
        this
    } else {
        Base64.decode(reversed().substring(24, length - 20), Base64.DEFAULT).toString(Charsets.UTF_8)
    }

    private fun joinUrl(path1: String, path2: String): String = path1.removeSuffix("/") + "/" + path2.removePrefix("/")

    companion object {
        private const val MAX_DEPTH = 3
        private val SEASON_INFO_REGEX = """(\([\s\w-]+\))(?: ?\[[\s\w-]+\])?$""".toRegex()
    }
}

internal fun String.trimInfo(): String {
    var newString = replaceFirst(LEADING_TAG_REGEX, "")
    while (TRAILING_INFO_REGEX.containsMatchIn(newString)) {
        newString = TRAILING_INFO_REGEX.replace(newString) { it.groups[2]?.value ?: "" }
    }
    return newString.trim()
}

private val LEADING_TAG_REGEX = """^\[\w+\] ?""".toRegex()
private val TRAILING_INFO_REGEX = """( ?\[[\s\w-]+\]| ?\([\s\w-]+\))(\.mkv|\.mp4|\.avi)?$""".toRegex()
