package eu.kanade.tachiyomi.animeextension.all.googledrive

import kotlinx.serialization.Serializable

@Serializable
class PostResponse(
    val nextPageToken: String? = null,
    val items: List<ResponseItem>? = null,
) {
    @Serializable
    class ResponseItem(
        val id: String,
        val title: String,
        val mimeType: String,
        val fileSize: String? = null,
        val createdDate: String? = null,
    )
}

@Serializable
class LinkData(
    val url: String,
    val type: String,
    val info: LinkDataInfo? = null,
)

@Serializable
class LinkDataInfo(
    val title: String,
    val size: String,
)

@Serializable
class DownloadResponse(
    val downloadUrl: String,
)

@Serializable
class DetailsJson(
    val title: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genre: List<String>? = null,
    val status: String? = null,
)
