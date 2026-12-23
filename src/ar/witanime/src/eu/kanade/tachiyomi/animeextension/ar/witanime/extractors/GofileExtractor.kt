package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest

/** Resolves public Gofile folders through a guest account and the website token. */
class GofileExtractor(private val client: OkHttpClient, private val headers: Headers) {

    suspend fun videosFromUrl(url: String, title: String): List<Video> {
        val contentId = url.toHttpUrl().pathSegments.lastOrNull { it.isNotEmpty() } ?: return emptyList()
        val userAgent = headers["User-Agent"].orEmpty()
        val token = client.post("$API_URL/accounts", headers, EMPTY_BODY).parseAs<AccountResponse>().data?.token
            ?.takeIf { it.isNotEmpty() } ?: return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Accept-Language", DEFAULT_LANGUAGE)
            .set("Authorization", "Bearer $token")
            .set("X-Website-Token", websiteToken(userAgent, DEFAULT_LANGUAGE, token))
            .set("X-BL", DEFAULT_LANGUAGE)
            .build()
        val downloadHeaders = headers.newBuilder()
            .set("Cookie", "accountToken=$token")
            .set("Referer", "https://gofile.io/")
            .build()
        return collectFiles(contentId, apiHeaders).mapNotNull { file ->
            // The player sends the account's cookie along, so only to Gofile itself
            val link = file.link?.takeIf { it.toHttpUrlOrNull()?.isGofile() == true } ?: return@mapNotNull null
            if (!file.isVideo()) return@mapNotNull null
            Video(videoUrl = link, videoTitle = title, headers = downloadHeaders)
        }
    }

    private fun HttpUrl.isGofile() = isHttps && (host == "gofile.io" || host.endsWith(".gofile.io"))

    private suspend fun collectFiles(
        contentId: String,
        apiHeaders: Headers,
        depth: Int = 0,
        visited: MutableSet<String> = mutableSetOf(),
    ): List<ContentData> {
        if (depth > MAX_DEPTH || !visited.add(contentId)) return emptyList()
        val files = mutableListOf<ContentData>()
        var page = 1
        while (page <= MAX_PAGES) {
            val response = client.get(
                "$API_URL/contents/$contentId?page=$page&pageSize=$PAGE_SIZE&sortField=name&sortDirection=1",
                apiHeaders,
            ).parseAs<ContentsResponse>()
            if (response.status != "ok") return files
            val folder = response.data ?: return files
            if (folder.type == "file") return listOf(folder)
            for (child in folder.children.values) {
                if (child.type == "folder") {
                    val nestedId = child.id ?: child.code ?: continue
                    files += collectFiles(nestedId, apiHeaders, depth + 1, visited)
                } else {
                    files += child
                }
            }
            if (response.metadata?.hasNextPage != true) break
            page++
        }
        return files
    }

    private fun websiteToken(userAgent: String, language: String, token: String): String {
        val window = System.currentTimeMillis() / 1000 / WINDOW_SECONDS
        val payload = "$userAgent::$language::$token::$window::$SALT"
        return MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun ContentData.isVideo(): Boolean {
        val mime = mimetype.orEmpty()
        val filename = name.orEmpty()
        return mime.startsWith("video/") || VIDEO_EXTENSIONS.any { filename.endsWith(it, ignoreCase = true) }
    }

    @Serializable
    private class AccountResponse(
        val data: AccountData? = null,
    )

    @Serializable
    private class AccountData(
        val token: String = "",
    )

    @Serializable
    private class ContentsResponse(
        val status: String = "",
        val data: ContentData? = null,
        val metadata: ContentsMetadata? = null,
    )

    @Serializable
    private class ContentsMetadata(
        val hasNextPage: Boolean = false,
    )

    @Serializable
    private class ContentData(
        val id: String? = null,
        val code: String? = null,
        val type: String = "",
        val name: String? = null,
        val mimetype: String? = null,
        val link: String? = null,
        val children: Map<String, ContentData> = emptyMap(),
    )

    companion object {
        private const val API_URL = "https://api.gofile.io"
        private const val SALT = "12af056dacea0b"
        private const val WINDOW_SECONDS = 14400
        private const val DEFAULT_LANGUAGE = "en-US"
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 50
        private const val MAX_DEPTH = 16
        private val EMPTY_BODY = ByteArray(0).toRequestBody()
        private val VIDEO_EXTENSIONS = listOf(".mp4", ".mkv", ".webm", ".m3u8")
    }
}
