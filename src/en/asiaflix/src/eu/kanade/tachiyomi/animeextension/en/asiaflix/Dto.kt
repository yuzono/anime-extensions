package eu.kanade.tachiyomi.animeextension.en.asiaflix

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.Serializable

@Serializable
class PagedDto(
    val hasNext: Boolean = false,
    val body: List<EntryDto> = emptyList(),
)

@Serializable
class NameDto(val name: String)

@Serializable
class EntryDto(
    private val name: String,
    val slug: String,
    private val altNames: List<String>? = null,
    private val originalName: String? = null,
    private val synopsis: String? = null,
    private val description: String? = null,
    private val image: String? = null,
    private val coverImage: String? = null,
    private val country: String? = null,
    private val releaseYear: String? = null,
    private val type: String? = null,
    private val status: String? = null,
    private val genres: List<NameDto>? = null,
    // some dramas return "episodes": null explicitly
    val episodes: List<EpisodeDto>? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        title = name
        url = slug
        thumbnail_url = image ?: coverImage
        status = when (this@EntryDto.status) {
            "Ongoing" -> SAnime.ONGOING
            "Completed" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    fun toSAnimeDetails() = toSAnime().apply {
        genre = genres?.joinToString { it.name }
        description = buildString {
            (synopsis ?: this@EntryDto.description)?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it) }

            val info = listOfNotNull(
                type?.takeIf { it.isNotBlank() }?.let { "Type: $it" },
                country?.takeIf { it.isNotBlank() }?.let { "Country: $it" },
                releaseYear?.takeIf { it.isNotBlank() }?.let { "Year: $it" },
                this@EntryDto.status?.takeIf { it.isNotBlank() }?.let { "Status: $it" },
            )
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString("\n"))
            }

            val otherNames = (listOfNotNull(originalName) + altNames.orEmpty())
                .map(String::trim)
                .filter { it.isNotEmpty() && it != name }
                .distinct()
            if (otherNames.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Alternative Names:\n")
                append(otherNames.joinToString("\n") { "• $it" })
            }
        }
    }
}

@Serializable
class EpisodeDto(
    val number: Float,
    val type: String? = null,
    val epUploadDate: String? = null,
    val streamUrls: List<StreamUrlDto>? = null,
)

@Serializable
class StreamUrlDto(
    val source: String = "",
    val url: String = "",
)

/** Episode url of versions before 37: the episode's embeds, Base64-encoded. */
@Serializable
class LegacyEpisodePayload(
    val urls: List<StreamUrlDto> = emptyList(),
)

@Serializable
class StreamResultDto(
    val sources: List<StreamFileDto> = emptyList(),
)

@Serializable
class StreamFileDto(
    val url: String = "",
    val isM3U8: Boolean = false,
)

@Serializable
class DramaVibeSourceDto(
    val src: String? = null,
    val list: List<String> = emptyList(),
)
