package eu.kanade.tachiyomi.animeextension.hi.toonworld4all

import kotlinx.serialization.Serializable

@Serializable
class ArchiveProps(
    val data: ArchiveResponse,
)

@Serializable
class ArchiveResponse(
    val data: ArchiveData,
)

@Serializable
class ArchiveData(
    val encodes: List<EncodeDto> = emptyList(),
)

@Serializable
class EncodeDto(
    val readable: ReadableDto? = null,
    val files: List<FileDto> = emptyList(),
)

@Serializable
class ReadableDto(
    val codec: String? = null,
    val size: String? = null,
)

@Serializable
class FileDto(
    val host: String,
    val link: String,
)

@Serializable
class RedirectToken(
    val url: String,
)
