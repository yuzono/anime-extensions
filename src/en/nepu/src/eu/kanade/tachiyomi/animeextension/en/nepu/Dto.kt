package eu.kanade.tachiyomi.animeextension.en.nepu

import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl

/** What a source button and its page say about a video, carried from the hoster to its video. */
@Serializable
class EmbedData(
    val path: String,
    val embedId: String,
    val contentId: String,
    val episodeId: String,
)

@Serializable
class DiscoveryFilter(
    val sorting: String,
    val type: String? = null,
    val category: String? = null,
    val imdb: String? = null,
    val quality: String? = null,
    val released: String? = null,
)

@Serializable
class SubtitlesDto(
    private val results: List<SubtitleDto> = emptyList(),
) {
    fun toTracks(baseUrl: HttpUrl): List<Track> {
        val seen = mutableMapOf<String, Int>()
        return results.mapNotNull { subtitle ->
            val url = baseUrl.resolve(subtitle.url) ?: return@mapNotNull null
            val label = if (subtitle.hearingImpaired) "${subtitle.languageName} (SDH)" else subtitle.languageName
            val count = (seen[label] ?: 0) + 1
            seen[label] = count
            Track(url.toString(), if (count > 1) "$label $count" else label)
        }
    }
}

@Serializable
class SubtitleDto(
    val url: String,
    @SerialName("language_name") val languageName: String,
    @SerialName("hi") val hearingImpaired: Boolean = false,
)
