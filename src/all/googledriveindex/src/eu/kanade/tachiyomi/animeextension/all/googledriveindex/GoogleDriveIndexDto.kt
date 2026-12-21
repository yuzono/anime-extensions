package eu.kanade.tachiyomi.animeextension.all.googledriveindex

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.RequestBody

@Serializable
data class ResponseData(
    val nextPageToken: String? = null,
    val data: DataObject,
) {
    @Serializable
    data class DataObject(
        val files: List<FileObject>,
    ) {
        @Serializable
        data class FileObject(
            val mimeType: String,
            val id: String,
            val name: String,
            val modifiedTime: String? = null,
            val size: String? = null,
            val rootIdx: Int? = null,
        )
    }
}

@Serializable
data class LinkData(
    val type: String,
    val url: String,
    val info: String? = null,
    val fragment: String? = null,
)

@Serializable
data class IdUrl(
    val id: String,
    val url: String,
    val referer: String,
    val type: String,
)

@Serializable
data class Details(
    val title: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genre: List<String>? = null,
    val status: String? = null,
)

@Serializable
class IndexRequest(
    private val password: String? = null,
    private val q: String? = null,
    private val id: String? = null,
    @SerialName("page_token") private val pageToken: String? = null,
    @SerialName("page_index") private val pageIndex: Int? = null,
) {
    fun toFormBody(): RequestBody = FormBody.Builder().apply {
        password?.let { add("password", it) }
        q?.let { add("q", it) }
        id?.let { add("id", it) }
        pageToken?.let { add("page_token", it) }
        pageIndex?.let { add("page_index", it.toString()) }
    }.build()
}

@Serializable
class IdPath(val path: String? = null)
