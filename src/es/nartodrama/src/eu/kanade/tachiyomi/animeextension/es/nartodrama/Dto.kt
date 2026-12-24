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
    @SerialName("tab_label") val label: String,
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
        thumbnail_url = posterUrl?.let { url.resolve(it)?.toString() }
        description = this@ProviderItemDto.description
        genre = tagNames.joinToString()
    }
}

/** Streams of an episode, with the same keys in the player's inline data and in the refresh response. */
@Serializable
class EpisodeItemDto(
    @SerialName("route_episode_number") val number: Int = 0,
    @SerialName("play_url") val playUrl: String? = null,
    @SerialName("direct_play_url") val directPlayUrl: String? = null,
    @SerialName("direct_play_is_local") val hasLocalCopy: Boolean = false,
    @SerialName("direct_audio_url") val audioUrl: String? = null,
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
    @SerialName("direct_subtitle_url") val directSubtitleUrl: String? = null,
    @SerialName("multi_subtitles") val subtitles: List<SubtitleDto>? = null,
    @SerialName("multi_resolutions") val resolutions: List<ResolutionDto>? = null,
)

@Serializable
class SubtitleDto(
    @SerialName("language_code") val language: String,
    val label: String,
    @SerialName("subtitle_url") val url: String? = null,
)

@Serializable
class ResolutionDto(
    val label: String,
    @SerialName("stream_url") val streamUrl: String? = null,
)
