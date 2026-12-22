package eu.kanade.tachiyomi.animeextension.en.jpfilms

import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup

@Serializable
class MoviesPageDto(
    val items: List<MovieDto>? = null,
    val page: Int = 1,
    @SerialName("total_pages") val totalPages: Int = 1,
)

@Serializable
class MovieDto(
    private val title: String,
    val slug: String,
    @SerialName("original_name") private val originalName: String? = null,
    private val thumb: String? = null,
    private val poster: String? = null,
    private val year: Int? = null,
    val kind: String? = null,
    val quality: String? = null,
    private val runtime: Int? = null,
    @SerialName("imdb_rating") private val imdbRating: Double? = null,
    @SerialName("episode_label") private val episodeLabel: String? = null,
    @SerialName("season_label") private val seasonLabel: String? = null,
    private val genres: List<TermDto>? = null,
    private val countries: List<TermDto>? = null,
    private val tags: List<TermDto>? = null,
    private val directors: List<TermDto>? = null,
    private val actors: List<TermDto>? = null,
    private val overview: String? = null,
    private val servers: List<ServerDto>? = null,
    private val related: List<MovieDto>? = null,
) {
    val serverList get() = servers.orEmpty()

    val relatedList get() = related.orEmpty()

    val isMovie get() = kind == "movie"

    fun toSAnime(originalTitle: Boolean) = SAnime.create().apply {
        url = "/$slug"
        title = originalName?.takeIf { originalTitle && it.isNotBlank() } ?: this@MovieDto.title
        thumbnail_url = thumb?.takeIf(String::isNotBlank) ?: poster?.takeIf(String::isNotBlank)
    }

    fun toDetailedSAnime(originalTitle: Boolean) = toSAnime(originalTitle).apply {
        genre = (genres.orEmpty() + tags.orEmpty()).map { it.name }.distinct().joinToString().ifEmpty { null }
        author = directors?.joinToString { it.name }?.ifEmpty { null }
        artist = actors?.joinToString { it.name }?.ifEmpty { null }
        status = when {
            isMovie || episodeLabel?.startsWith("Full", ignoreCase = true) == true -> SAnime.COMPLETED
            kind == "tv-series" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        if (isMovie) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            overview?.takeIf(String::isNotBlank)?.let { html ->
                val body = Jsoup.parseBodyFragment(html).body()
                val paragraphs = body.select("p").map { it.text() }.filter(String::isNotEmpty)
                append(paragraphs.ifEmpty { listOf(body.text()) }.joinToString("\n\n"))
                append("\n\n")
            }
            val altTitle = if (title == this@MovieDto.title) originalName else this@MovieDto.title
            altTitle?.takeIf { it.isNotBlank() && it != title }?.let { append("Other title: $it\n") }
            year?.let { append("Year: $it\n") }
            countries?.takeIf { it.isNotEmpty() }?.let { list -> append("Country: ${list.joinToString { it.name }}\n") }
            runtime?.takeIf { it > 0 }?.let { append("Runtime: $it min\n") }
            quality?.takeIf(String::isNotBlank)?.let { append("Quality: $it\n") }
            (seasonLabel ?: episodeLabel)?.takeIf { !isMovie && it.isNotBlank() }?.let { append("Episodes: $it\n") }
            imdbRating?.takeIf { it > 0 }?.let { append("IMDb: $it\n") }
        }.trim()
    }
}

@Serializable
class TermDto(val name: String)

@Serializable
class ServerDto(
    val name: String,
    private val episodes: List<EpisodeDto>? = null,
) {
    val episodeList get() = episodes.orEmpty()
}

@Serializable
class EpisodeDto(
    val id: Int,
    val name: String,
    private val season: Int? = null,
    private val number: Int? = null,
    @SerialName("sources_url") val sourcesUrl: String? = null,
) {
    val seasonNumber get() = season ?: 1

    val episodeNumber get() = number ?: 1
}

@Serializable
class SourcesDto(
    val sources: List<SourceDto>? = null,
    val subs: List<SubtitleDto>? = null,
    val reason: String? = null,
)

@Serializable
class SourceDto(
    val file: String? = null,
    val type: String? = null,
)

@Serializable
class SubtitleDto(
    val url: String? = null,
    val label: String? = null,
    val lang: String? = null,
)

@Serializable
class HosterData(
    val sourcesUrl: String,
    val slug: String,
    val quality: String? = null,
)
