package eu.kanade.tachiyomi.animeextension.all.netmirror

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class SearchResponse(
    val searchResult: List<SearchItem> = emptyList(),
)

@Serializable
class SearchItem(
    val id: String,
    val t: String? = null,
)

@Serializable
class PostResponse(
    val title: String? = null,
    val genre: String? = null,
    val director: String? = null,
    val cast: String? = null,
    val desc: String? = null,
    val year: String? = null,
    val ua: String? = null,
    val runtime: String? = null,
    val match: String? = null,
    val episodes: List<EpisodeDto?>? = null,
    val nextPageShow: Int? = null,
    val nextPageSeason: String? = null,
    val season: List<SeasonDto>? = null,
    val suggest: List<SuggestDto>? = null,
)

fun PostResponse.toSAnime(anime: SAnime, posterUrl: String) = SAnime.create().apply {
    url = anime.url
    title = this@toSAnime.title?.trim()?.takeIf { it.isNotEmpty() } ?: anime.title
    genre = this@toSAnime.genre?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)?.joinToString()
    author = director?.takeIf { it.isNotBlank() } ?: cast?.takeIf { it.isNotBlank() }
    description = buildString {
        desc?.takeIf { it.isNotBlank() }?.let { append(it.trim()).append("\n\n") }
        listOfNotNull(
            year?.takeIf { it.isNotBlank() }?.let { "Year: $it" },
            ua?.takeIf { it.isNotBlank() }?.let { "Age Rating: $it" },
            runtime?.takeIf { it.isNotBlank() }?.let { "Runtime: $it" },
            match?.takeIf { it.isNotBlank() }?.let { "Rating: $it" },
        ).joinTo(this, "\n")
    }.trim()
    thumbnail_url = posterUrl
    status = SAnime.UNKNOWN
    initialized = true
}

@Serializable
class EpisodesResponse(
    val episodes: List<EpisodeDto?>? = null,
    val nextPageShow: Int? = null,
)

@Serializable
class EpisodeDto(
    val id: String,
    val t: String? = null,
    val ep: String? = null,
    val s: String? = null,
)

fun EpisodeDto.toSEpisode() = SEpisode.create().apply {
    val number = ep?.removePrefix("E")?.toFloatOrNull()
    val season = s?.removePrefix("S").orEmpty()
    url = id
    name = buildString {
        if (season.isNotEmpty()) append("S$season ")
        append("E${number?.toString()?.removeSuffix(".0") ?: ep.orEmpty()}")
        t?.takeIf { it.isNotBlank() }?.let { append(" - ").append(it.trim()) }
    }
    episode_number = number ?: 1f
}

@Serializable
class SeasonDto(
    val id: String,
)

@Serializable
class SuggestDto(
    val id: String? = null,
    val title: String? = null,
)

@Serializable
class PlaylistItem(
    val sources: List<PlaylistSource>? = null,
    val tracks: List<PlaylistTrack>? = null,
)

@Serializable
class PlaylistSource(
    val file: String? = null,
    val label: String? = null,
)

@Serializable
class PlaylistTrack(
    val kind: String? = null,
    val file: String? = null,
    val label: String? = null,
)

@Serializable
class NewTvCheckResponse(
    @SerialName("token_hash") val tokenHash: String? = null,
)

@Serializable
class NewTvOtpResponse(
    val usertoken: String? = null,
)

@Serializable
class NewTvPlayerResponse(
    @SerialName("video_link") val videoLink: String? = null,
    val referer: String? = null,
)
