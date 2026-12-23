package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class DirectoryDto(
    val data: List<AnimeItemDto>,
    @SerialName("current_page") val currentPage: Int,
    @SerialName("last_page") val lastPage: Int,
)

@Serializable
class AnimeItemDto(
    private val name: String,
    private val slug: String,
    private val poster: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = animeUrl(slug)
        title = name
        thumbnail_url = poster?.let { "$IMAGE_URL/w300$it" }
    }
}

@Serializable
class HomeDto(val episodes: List<LatestEpisodeDto>)

@Serializable
class LatestEpisodeDto(
    @SerialName("anime_title") private val animeTitle: String,
    @SerialName("anime_slug") val animeSlug: String,
    @SerialName("anime_image") private val animeImage: String? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = animeUrl(animeSlug)
        title = animeTitle.trim()
        thumbnail_url = animeImage?.let { "$IMAGE_URL/w300$it" }
    }
}

@Serializable
class AnimePageDto(
    val anime: AnimeDto,
    val episodes: List<EpisodeDto>,
    val relations: RelationsDto? = null,
)

@Serializable
class AnimeDto(
    val name: String,
    val slug: String,
    @SerialName("name_alternative") val nameAlternative: String? = null,
    val poster: String? = null,
    val overview: String? = null,
    val aired: String? = null,
    val type: String? = null,
    val status: Int? = null,
    val premiered: String? = null,
    val genres: String? = null,
    val rating: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
)

@Serializable
class EpisodeDto(
    val number: Float,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
class RelationsDto(
    val prequel: List<AnimeItemDto> = emptyList(),
    val sequel: List<AnimeItemDto> = emptyList(),
    val related: List<AnimeItemDto> = emptyList(),
)

@Serializable
class EpisodePageDto(val players: List<PlayerDto>)

@Serializable
class PlayerDto(
    val language: String,
    @SerialName("server_name") val serverName: String,
    @SerialName("bridge_url") val bridgeUrl: String,
)

internal const val IMAGE_URL = "https://image.tmdb.org/t/p"

internal fun animeUrl(slug: String) = "/anime/$slug"
