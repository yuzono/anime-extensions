package eu.kanade.tachiyomi.animeextension.en.superstream

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.toJsonString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Stored in SAnime.url; same shape as the removed extension, so library entries keep working
@Serializable
class LoadData(
    val id: Int,
    val type: Int? = null,
)

// Stored in SEpisode.url; same shape as the removed extension
@Serializable
class LinkData(
    val id: Int,
    val type: Int,
    val season: Int? = null,
    val episode: Int? = null,
)

@Serializable
class ApiResponse<T>(
    val code: Int,
    val msg: String? = null,
    val data: T? = null,
)

@Serializable
class HomeRow(
    val type: String? = null,
    val list: List<ListItem> = emptyList(),
)

@Serializable
class ListItem(
    private val id: Int? = null,
    private val title: String? = null,
    @SerialName("box_type") private val boxType: Int? = null,
    private val poster: String? = null,
    @SerialName("poster_2") private val poster2: String? = null,
    @SerialName("poster_org") private val posterOrg: String? = null,
) {
    fun toSAnime(): SAnime? {
        val id = id ?: return null
        val type = boxType?.takeIf { it == TYPE_MOVIE || it == TYPE_SERIES } ?: return null
        val title = title ?: return null
        return SAnime.create().apply {
            url = LoadData(id, type).toJsonString()
            this.title = title
            thumbnail_url = posterOrg ?: poster ?: poster2
        }
    }
}

@Serializable
class Detail(
    val title: String,
    private val description: String? = null,
    private val cats: String? = null,
    private val poster: String? = null,
    @SerialName("poster_org") private val posterOrg: String? = null,
    private val released: String? = null,
    private val director: String? = null,
    private val writer: String? = null,
    private val actors: String? = null,
    @SerialName("imdb_rating") private val imdbRating: String? = null,
    val season: List<Int> = emptyList(),
) {
    fun toSAnime(isMovie: Boolean) = SAnime.create().apply {
        title = this@Detail.title
        thumbnail_url = posterOrg ?: poster
        genre = cats?.split(",")
            ?.filter { it.isNotBlank() }
            ?.joinToString { cat -> cat.trim().replaceFirstChar { it.uppercase() } }
        author = writer?.people()?.firstOrNull()
        artist = director?.people()?.firstOrNull()
        status = if (isMovie) SAnime.COMPLETED else SAnime.UNKNOWN
        description = buildString {
            this@Detail.description?.takeIf { it.isNotBlank() }?.let { append(it).append("\n\n") }
            imdbRating?.takeIf { it.isNotBlank() }?.let { append("IMDb: ").append(it).append("\n") }
            released?.takeIf { it.isNotBlank() }?.let { append("Released: ").append(it).append("\n") }
            writer?.people()?.takeIf { it.isNotEmpty() }?.let { append("Writers: ").append(it.joinToString()).append("\n") }
            director?.people()?.takeIf { it.isNotEmpty() }?.let { append("Directors: ").append(it.joinToString()).append("\n") }
            actors?.people()?.takeIf { it.isNotEmpty() }?.let { append("Cast: ").append(it.take(10).joinToString()).append("\n") }
        }.trim()
        initialized = true
    }

    private fun String.people() = substringBefore("\n").split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}

@Serializable
class EpisodeDto(
    private val id: Int,
    private val tid: Int? = null,
    private val season: Int,
    private val episode: Int,
    private val title: String? = null,
    @SerialName("source_file") val sourceFile: Int? = null,
    @SerialName("released_timestamp") private val releasedTimestamp: Long? = null,
) {
    fun toSEpisode(seriesId: Int) = SEpisode.create().apply {
        url = LinkData(tid ?: seriesId, TYPE_SERIES, season, episode).toJsonString()
        name = buildString {
            append("Season ").append(season).append(" Ep ").append(episode)
            title?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        }
        episode_number = episode.toFloat()
        date_upload = releasedTimestamp?.times(1000) ?: 0L
    }
}

// ============================== FebBox ===============================

@Serializable
class ShareResponse(
    val data: ShareData? = null,
)

@Serializable
class ShareData(
    @SerialName("share_link") val shareLink: String? = null,
)

@Serializable
class FileListResponse(
    val code: Int,
    val msg: String? = null,
    val data: FileListData? = null,
)

@Serializable
class FileListData(
    @SerialName("file_list") val fileList: List<FebFile> = emptyList(),
)

@Serializable
class FebFile(
    val fid: Long,
    @SerialName("file_name") val fileName: String,
    @SerialName("file_size") val fileSize: String? = null,
    @SerialName("is_dir") val isDir: Int = 0,
)

@Serializable
class QualityListResponse(
    val html: String? = null,
    val msg: String? = null,
)

const val TYPE_MOVIE = 1
const val TYPE_SERIES = 2
