package eu.kanade.tachiyomi.animeextension.es.dramadunyam

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SeriesPage(
    val data: List<SeriesDto>,
    private val page: Int,
    private val pages: Int,
) {
    val hasNextPage get() = page < pages
}

@Serializable
class LatestPage(
    val items: List<SeriesDto>,
    @SerialName("devam") val hasNextPage: Boolean,
)

@Serializable
class RankingPage(val items: List<SeriesDto>)

@Serializable
class SeriesDto(
    val id: String,
    private val slug: String,
    private val title: String,
    private val cover: String? = null,
    private val platform: String? = null,
    private val description: String? = null,
    @SerialName("total_episodes") private val totalEpisodes: Int? = null,
    @SerialName("available_episodes") val availableEpisodes: Int = 0,
    val similar: List<SeriesDto> = emptyList(),
) {
    fun toSAnime(siteRoot: String) = SAnime.create().apply {
        url = "/serie/$slug"
        title = this@SeriesDto.title
        thumbnail_url = cover?.let { if (it.startsWith("/")) siteRoot + it else it }
        author = platform
        description = this@SeriesDto.description
        status = when {
            totalEpisodes == null -> SAnime.UNKNOWN
            availableEpisodes < totalEpisodes -> SAnime.ONGOING
            else -> SAnime.COMPLETED
        }
    }
}

@Serializable
class PlaybackDto(
    val url: String? = null,
    @SerialName("altyazilar") val subtitles: List<SubtitleDto> = emptyList(),
)

@Serializable
class SubtitleDto(
    @SerialName("dil") val language: String,
    val src: String,
)
