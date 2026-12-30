package eu.kanade.tachiyomi.animeextension.en.kayoanime

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.parser.Parser

// ============================== WordPress =============================

@Serializable
class PostDto(
    private val link: String,
    private val title: RenderedDto,
    @SerialName("_embedded") private val embedded: EmbeddedDto? = null,
) {
    fun toSAnime(cleanTitle: (String) -> String) = SAnime.create().apply {
        url = link.toHttpUrl().encodedPath
        title = cleanTitle(Parser.unescapeEntities(this@PostDto.title.rendered, false))
        thumbnail_url = embedded?.featuredMedia?.firstOrNull()?.thumbnailUrl
    }
}

@Serializable
class RenderedDto(val rendered: String)

@Serializable
class EmbeddedDto(
    @SerialName("wp:featuredmedia") val featuredMedia: List<MediaDto>? = null,
)

@Serializable
class MediaDto(
    @SerialName("source_url") private val sourceUrl: String? = null,
    @SerialName("media_details") private val mediaDetails: MediaDetailsDto? = null,
) {
    val thumbnailUrl get() = mediaDetails?.sizes?.get("medium_large")?.sourceUrl ?: sourceUrl
}

@Serializable
class MediaDetailsDto(val sizes: Map<String, MediaSizeDto>? = null)

@Serializable
class MediaSizeDto(@SerialName("source_url") val sourceUrl: String? = null)

// ============================ Google Drive ============================

@Serializable
class GDrivePostResponse(
    val nextPageToken: String? = null,
    val items: List<GDriveItem>? = null,
)

@Serializable
class GDriveItem(
    val id: String,
    val title: String,
    val mimeType: String,
    val fileSize: String? = null,
)

// ============================= Drive index ============================

@Serializable
class IndexRequestDto(
    @SerialName("page_token") val pageToken: String,
    @SerialName("page_index") val pageIndex: Int,
    val password: String,
    val id: String,
    val type: String,
)

@Serializable
class IndexResponseDto(
    val nextPageToken: String? = null,
    val data: IndexDataDto? = null,
)

@Serializable
class IndexDataDto(val files: List<IndexFileDto> = emptyList())

@Serializable
class IndexFileDto(
    val mimeType: String,
    val name: String,
    val size: String? = null,
)
