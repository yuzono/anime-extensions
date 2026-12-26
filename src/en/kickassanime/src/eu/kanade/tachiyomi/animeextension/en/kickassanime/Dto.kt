package eu.kanade.tachiyomi.animeextension.en.kickassanime

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
class PopularResponseDto(
    @SerialName("page_count") val pageCount: Int,
    val result: List<AnimeItemDto>,
)

@Serializable
class RecentsResponseDto(
    val hadNext: Boolean,
    val result: List<AnimeItemDto>,
)

@Serializable
class SearchResponseDto(
    val result: List<AnimeItemDto>,
    val maxPage: Int,
)

@Serializable
class SearchRequestDto(
    val page: Int,
    val query: String,
    val filters: String? = null,
)

@Serializable
class AnimeItemDto(
    val title: String,
    @SerialName("title_en") val titleEn: String? = null,
    val slug: String,
    val poster: PosterDto? = null,
)

@Serializable
class PosterDto(val hq: String) {
    val path get() = "image/poster/$hq.webp"
}

@Serializable
class AnimeInfoDto(
    val title: String,
    @SerialName("title_en") val titleEn: String? = null,
    @SerialName("title_original") val titleOriginal: String? = null,
    val poster: PosterDto? = null,
    val genres: List<String> = emptyList(),
    val season: String? = null,
    val status: String? = null,
    val synopsis: String? = null,
    val type: String? = null,
    val year: Int? = null,
)

@Serializable
class LanguagesDto(val result: List<String>)

@Serializable
class EpisodeResponseDto(
    val pages: List<JsonElement>, // Only its size is used
    val result: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    val slug: String,
    val title: String? = null,
    @SerialName("episode_string") val episodeString: String,
)

@Serializable
class ServersDto(val servers: List<ServerDto>)

@Serializable
class ServerDto(
    val name: String,
    val src: String,
)

@Serializable
class KaaDto(val fetch: KaaFetchDto)

@Serializable
class KaaFetchDto(
    @SerialName("ShowDetail:0") val detail: KaaDetailDto,
)

@Serializable
class KaaDetailDto(val related: List<AnimeItemDto> = emptyList())
