package eu.kanade.tachiyomi.animeextension.en.moviewala

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
class SearchResponse(val hits: List<SearchHit>)

@Serializable
class SearchHit(
    private val title: String,
    private val slug: String? = null,
    private val contentType: String? = null,
    private val href: String? = null,
    private val posterKey: String? = null,
    private val posterPath: String? = null,
) {
    fun toSAnime(): SAnime? {
        val path = when {
            !slug.isNullOrEmpty() -> if (contentType == "tv") "/en/series/$slug" else "/en/movies/$slug"
            !href.isNullOrEmpty() -> hrefPath(href) ?: return null
            else -> return null
        }
        return SAnime.create().apply {
            url = path
            title = this@SearchHit.title
            thumbnail_url = when {
                !posterKey.isNullOrEmpty() -> "https://img.moviewala.tv/$posterKey/342.webp"
                !posterPath.isNullOrEmpty() -> "https://image.tmdb.org/t/p/w342$posterPath"
                else -> null
            }
        }
    }

    // Keeps only the path and query, so the title is always requested from the configured site.
    // A relative href is parsed against a placeholder host, which is dropped.
    private fun hrefPath(href: String): String? {
        val url = href.toHttpUrlOrNull()
            ?: href.takeIf { it.startsWith("/") && !it.startsWith("//") }?.let { "https://localhost$it".toHttpUrlOrNull() }
            ?: return null
        return url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
    }
}

// The details page's player props.
@Serializable
class PageProps(
    val playerUrl: String? = null,
    val tmdbId: Long? = null,
    val contentType: String,
)

@Serializable
class LdPerson(val name: String? = null)

@Serializable
class LdRating(val ratingValue: String? = null)

@Serializable
class LdMedia(
    @SerialName("@type") val type: String? = null,
    val name: String? = null,
    val description: String? = null,
    val image: String? = null,
    val datePublished: String? = null,
    val genre: List<String> = emptyList(),
    val director: JsonElement? = null,
    val creator: JsonElement? = null,
    val aggregateRating: LdRating? = null,
) {
    val directors: List<String> get() = names(director) + names(creator)

    private fun names(element: JsonElement?): List<String> = when (element) {
        is JsonArray -> element.flatMap(::names)
        is JsonObject -> listOfNotNull(element["name"]?.jsonPrimitive?.contentOrNull)
        else -> emptyList()
    }
}

@Serializable
class SubtitleDto(
    val url: String,
    val language: String? = null,
)

@Serializable
class PlaybackDto(
    val hls: String? = null,
    val file: String? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
)

// A movie on the player page.
@Serializable
class MoviePlayerDto(val playback: PlaybackDto)

// A series on the player page.
@Serializable
class SeriesPlayerDto(val seasons: List<SeasonDto>)

@Serializable
class SeasonDto(
    @SerialName("season_number") val seasonNumber: Int,
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    @SerialName("episode_number") val episodeNumber: Int,
    @SerialName("is_ready") val isReady: Boolean = true,
    val playback: PlaybackDto? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
)

@Serializable
class FallbackResponse(val data: FallbackData? = null, val code: String? = null)

@Serializable
class FallbackData(val playback: FallbackPlayback? = null)

@Serializable
class FallbackPlayback(val hls: String? = null, val file: String? = null)
