package aniyomi.lib.megaextractor

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import java.io.IOException

/** Resolves public MEGA file/embed links to a decrypted, seekable local stream. */
class MegaExtractor(private val client: OkHttpClient, headers: Headers) {

    private val headers = headers.newBuilder()
        .removeAll("Cookie")
        .removeAll("Authorization")
        .removeAll("Host")
        .removeAll("Range")
        .build()

    /** Fetches only file metadata; media is fetched and decrypted as the player reads it. */
    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val link = url.toHttpUrl()
        require(link.host.removePrefix("www.") in MEGA_HOSTS) { "Invalid MEGA host" }
        val fragment = link.fragment.orEmpty()
        val parts = if (fragment.startsWith('!')) {
            fragment.drop(1).split('!')
        } else {
            require(link.pathSegments.firstOrNull() in listOf("file", "embed")) { "Not a MEGA file link" }
            listOf(link.pathSegments.last(), fragment)
        }
        require(parts.size == 2 && FILE_ID.matches(parts[0])) { "Invalid MEGA file link" }
        val key = parts[1].decodeBase64()?.toByteArray()
        require(key?.size == 32) { "Invalid MEGA file key" }

        val file = apiCall<FileRequest, FileResponse>(API_URL.toHttpUrl(), FileRequest("g", 1, parts[0]))
        return listOf(localVideo(file, key!!, "${prefix}Mega"))
    }

    /**
     * Resolves a Transfer.it link, MEGA's file transfer service. A transfer may hold several
     * files, so its largest one is taken as the video. Unlike MEGA links, the file keys come from
     * the API instead of the URL.
     */
    suspend fun videosFromTransferUrl(url: String, prefix: String = ""): List<Video> {
        val link = url.toHttpUrl()
        require(link.host.removePrefix("www.") == TRANSFER_HOST && link.pathSegments.firstOrNull() == "t") { "Not a Transfer.it link" }
        val transferId = link.pathSegments.getOrNull(1)
        require(transferId != null && TRANSFER_ID.matches(transferId)) { "Invalid Transfer.it link" }

        val apiUrl = API_URL.toHttpUrl().newBuilder().addQueryParameter("x", transferId).build()
        val file = apiCall<NodesRequest, NodesResponse>(apiUrl, NodesRequest("f", 1, 1)).nodes
            .filter { it.type == FILE_NODE }
            .maxByOrNull { it.size }
            ?: throw IOException("Transfer.it transfer has no files")
        val key = file.key.decodeBase64()?.toByteArray()
        require(key?.size == 32) { "Invalid Transfer.it file key" }

        val download = apiCall<NodeFileRequest, FileResponse>(apiUrl, NodeFileRequest("g", 1, file.handle))
        return listOf(localVideo(download, key!!, "${prefix}TransferIt"))
    }

    private fun localVideo(file: FileResponse, key: ByteArray, title: String): Video {
        if (file.size <= 0) throw IOException("MEGA file is empty")
        val downloadUrl = file.downloadUrl.toHttpUrl().newBuilder().scheme("https").build()
        require(downloadUrl.host.endsWith(".mega.co.nz")) { "Invalid MEGA download host" }
        val localUrl = MegaStreamServer.register(client, downloadUrl, file.size, key, headers)
        return Video(videoUrl = localUrl, videoTitle = title)
    }

    // The API answers with a bare error code instead of an object when a file is gone.
    private suspend inline fun <reified R, reified T> apiCall(url: HttpUrl, request: R): T = try {
        client.post(url, headers, listOf(request).toJsonRequestBody())
            .parseAs<List<T>>()
            .singleOrNull()
    } catch (e: SerializationException) {
        throw IOException("MEGA file is unavailable", e)
    } ?: throw IOException("MEGA file is unavailable")

    @Serializable
    private class FileRequest(
        @SerialName("a") val action: String,
        @SerialName("g") val requestDownloadUrl: Int,
        @SerialName("p") val fileId: String,
    )

    @Serializable
    private class NodeFileRequest(
        @SerialName("a") val action: String,
        @SerialName("g") val requestDownloadUrl: Int,
        @SerialName("n") val nodeId: String,
    )

    @Serializable
    private class NodesRequest(
        @SerialName("a") val action: String,
        @SerialName("c") val compact: Int,
        @SerialName("r") val recursive: Int,
    )

    @Serializable
    private class NodesResponse(@SerialName("f") val nodes: List<Node>)

    @Serializable
    private class Node(
        @SerialName("h") val handle: String,
        @SerialName("t") val type: Int,
        @SerialName("k") val key: String = "",
        @SerialName("s") val size: Long = 0,
    )

    @Serializable
    private class FileResponse(
        @SerialName("g") val downloadUrl: String,
        @SerialName("s") val size: Long,
    )

    private companion object {
        const val API_URL = "https://g.api.mega.co.nz/cs"
        val MEGA_HOSTS = setOf("mega.nz", "mega.co.nz")
        const val TRANSFER_HOST = "transfer.it"
        const val FILE_NODE = 0
        val FILE_ID = Regex("[A-Za-z0-9_-]{8}")
        val TRANSFER_ID = Regex("[A-Za-z0-9_-]{12}")
    }
}
