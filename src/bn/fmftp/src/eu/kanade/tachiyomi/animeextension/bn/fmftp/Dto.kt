package eu.kanade.tachiyomi.animeextension.bn.fmftp

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class FmFtpResponse(
    val pages: Int? = null,
    @SerialName("current_page") val currentPage: Int? = null,
    val data: List<FmFtpContent>,
) {
    val hasNextPage: Boolean
        get() = currentPage != null && currentPage < (pages ?: 0)
}

@Serializable
class FmFtpError(
    val name: String? = null,
    val message: String? = null,
)

@Serializable
class FmFtpContent(
    val id: Int,
    val title: String,
    @SerialName("poster_path") private val posterPath: String? = null,
    private val genre: String? = null,
    private val overview: String? = null,
    @SerialName("Library") private val library: FmFtpLibrary? = null,
    val episodes: List<FmFtpEpisode>? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        val type = library?.type ?: TYPE_MOVIE
        url = "/watch?type=$type&id=${this@FmFtpContent.id}"
        title = this@FmFtpContent.title
        thumbnail_url = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        genre = this@FmFtpContent.genre
        description = overview
        // The API has no airing status for TV shows
        status = if (type == TYPE_MOVIE) SAnime.COMPLETED else SAnime.UNKNOWN
        initialized = true
    }

    companion object {
        const val TYPE_MOVIE = "MOVIE"
        const val TYPE_TV_SHOW = "TV_SHOW"
    }
}

@Serializable
class FmFtpLibrary(
    val type: String? = null,
)

@Serializable
class FmFtpEpisode(
    private val id: Int,
    private val name: String? = null,
    @SerialName("season_number") private val seasonNumber: Int? = null,
    @SerialName("episode_number") private val episodeNumber: Int? = null,
) {
    // The url carries the stream parameters (type, id) and the show id, which the site's episode page needs
    fun toSEpisode(showId: String) = SEpisode.create().apply {
        val season = seasonNumber ?: 1
        val episode = episodeNumber ?: 0
        name = "S$season E$episode" + if (this@FmFtpEpisode.name.isNullOrBlank()) "" else " - ${this@FmFtpEpisode.name}"
        url = "/watch?type=tv_shows&id=${this@FmFtpEpisode.id}&show=$showId"
        episode_number = when {
            // Specials have no place in the numbering
            season <= 0 -> -1F
            season > 1 -> ((season - 1) * 1000 + episode).toFloat()
            else -> episode.toFloat()
        }
    }
}
