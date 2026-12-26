package eu.kanade.tachiyomi.animeextension.all.newgrounds

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class ResponseDto(
    val content: String,
)

@Serializable
class VisualLinksResponseDto(
    val simples: Map<String, Map<String, EpisodeDataDto>>,
)

@Serializable
class EpisodeDataDto(
    val id: Int,
    val title: String,
    val user: UploaderDto,
)

@Serializable
class UploaderDto(
    @SerialName("user_name")
    val userName: String,
)

@Serializable
class VideoDto(
//    val id: Int,
//    val title: String,
//    val author: String,
    val sources: Map<String, List<VideoSourceDto>>,
)

@Serializable
class VideoSourceDto(
//    val type: String,
    val src: String,
)
