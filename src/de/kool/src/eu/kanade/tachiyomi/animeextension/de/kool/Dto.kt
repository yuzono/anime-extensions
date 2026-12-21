package eu.kanade.tachiyomi.animeextension.de.kool

import kotlinx.serialization.Serializable

@Serializable
class CatalogDto(
    val items: List<ItemDto> = emptyList(),
    val nextCursor: String? = null,
)

@Serializable
class ItemDto(
    val id: String,
    val type: String,
    val name: String,
    val description: String? = null,
    val releaseDate: String? = null,
    val images: ImagesDto? = null,
    val genres: List<String> = emptyList(),
    val production: List<String> = emptyList(),
    val director: List<PersonDto> = emptyList(),
    val tags: List<String> = emptyList(),
    val season: Int? = null,
    val episode: Int? = null,
    val catalogs: List<ItemCatalogDto> = emptyList(),
)

@Serializable
class ImagesDto(
    val poster: String? = null,
    val backdrops: List<String> = emptyList(),
    val logo: String? = null,
)

@Serializable
class PersonDto(val name: String)

@Serializable
class ItemCatalogDto(
    val id: String,
    val name: String,
    val type: String,
    val season: Int? = null,
    val items: List<ItemDto> = emptyList(),
)

@Serializable
class SourcesDto(val sources: List<SourceDto> = emptyList())

@Serializable
class SourceDto(
    val url: String,
    val name: String? = null,
    val quality: String? = null,
    val languages: List<String> = emptyList(),
)

@Serializable
class ResolvedDto(val url: String? = null)
