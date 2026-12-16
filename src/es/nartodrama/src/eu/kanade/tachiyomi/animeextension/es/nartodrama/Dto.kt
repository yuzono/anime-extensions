package eu.kanade.tachiyomi.animeextension.es.nartodrama

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
class ProviderSectionsDto(val sections: List<ProviderSectionDto> = emptyList())

@Serializable
class ProviderSectionDto(
    @SerialName("tab_key") val tabKey: String,
    val items: List<ProviderItemDto> = emptyList(),
)

@Serializable
class ProviderItemDto(
    private val title: String,
    private val description: String? = null,
    @SerialName("poster_url") private val posterUrl: String? = null,
    @SerialName("watch_url") private val watchUrl: String,
    @SerialName("tag_names") private val tagNames: List<String> = emptyList(),
) {
    fun toSAnime() = SAnime.create().apply {
        // Provider titles open through an import route that redirects to the regular detail page.
        val url = watchUrl.toHttpUrl()
        this.url = url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()
        title = this@ProviderItemDto.title
        thumbnail_url = posterUrl
        description = this@ProviderItemDto.description
        genre = tagNames.joinToString()
    }
}

@Serializable
class EpisodeItemDto(
    @SerialName("route_episode_number") val number: Int,
    @SerialName("play_url") val playUrl: String = "",
    @SerialName("direct_play_url") val directPlayUrl: String = "",
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
    @SerialName("direct_subtitle_url") val directSubtitleUrl: String? = null,
    @SerialName("multi_resolutions") val resolutions: List<ResolutionDto> = emptyList(),
)

@Serializable
class ResolutionDto(
    val label: String,
    @SerialName("stream_url") val streamUrl: String,
)
