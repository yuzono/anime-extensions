package eu.kanade.tachiyomi.animeextension.es.azanimex

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class EpisodeLink(
    val host: String,
    val url: String,
)

@Serializable
class TabsConfig(
    val instanceKey: String,
)

@Serializable
class TabContent(
    val html: String,
)

@Serializable
class FireloadPage(
    val dlink: String,
)

@Serializable
class MediaFireResponse<T>(
    val response: T,
)

@Serializable
class MediaFireFolderResponse(
    val result: String,
    @SerialName("folder_content") val folderContent: MediaFireFolderContent? = null,
)

@Serializable
class MediaFireFolderContent(
    @SerialName("more_chunks") val moreChunks: String? = null,
    val files: List<MediaFireFile>? = null,
    val folders: List<MediaFireFolder>? = null,
)

@Serializable
class MediaFireFileInfoResponse(
    val result: String,
    @SerialName("file_info") val fileInfo: MediaFireFile? = null,
)

@Serializable
class MediaFireFile(
    val quickkey: String,
    val filename: String,
    val created: String? = null,
)

@Serializable
class MediaFireFolder(
    val folderkey: String,
)
