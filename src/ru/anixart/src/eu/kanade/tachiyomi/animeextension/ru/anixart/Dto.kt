package eu.kanade.tachiyomi.animeextension.ru.anixart

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
class CatalogResponse(val content: List<Release> = emptyList())

@Serializable
class ReleaseResponse(val release: Release)

@Serializable
class TypesResponse(val types: List<Dubbing> = emptyList())

@Serializable
class SourcesResponse(val sources: List<Player> = emptyList())

@Serializable
class EpisodesResponse(val episodes: List<ApiEpisode> = emptyList())

@Serializable
class Release(
    val id: Int,
    @SerialName("title_ru") val titleRu: String? = null,
    @SerialName("title_original") val titleOriginal: String? = null,
    @SerialName("title_alt") val titleAlt: String? = null,
    val year: String? = null,
    val category: IdName? = null,
    val status: IdName? = null,
    @SerialName("episodes_total") val episodesTotal: Int? = null,
    @SerialName("episodes_released") val episodesReleased: Int? = null,
    val description: String? = null,
    val image: String? = null,
    val poster: String? = null,
    val genres: String? = null,
    val grade: Float? = null,
    @SerialName("vote_count") val voteCount: Int? = null,
    @SerialName("age_rating") val ageRating: Int? = null,
    val studio: String? = null,
    @SerialName("related_releases") val relatedReleases: List<Release> = emptyList(),
    @SerialName("recommended_releases") val recommendedReleases: List<Release> = emptyList(),
    @SerialName("screenshot_images") val screenshotImages: List<String> = emptyList(),
)

@Serializable
class IdName(val id: Int, val name: String? = null)

@Serializable
class Dubbing(
    val id: Int,
    val name: String? = null,
    @SerialName("is_sub") val isSub: Boolean = false,
    @SerialName("episodes_count") val episodesCount: Int = 0,
)

@Serializable
class Player(
    val id: Int,
    val name: String? = null,
)

@Serializable
class ApiEpisode(
    val position: Int? = null,
    val name: String? = null,
    val url: String? = null,
    val iframe: Boolean = false,
)

@Serializable
class FilterRequest(
    val sort: Int? = null,
    val genres: List<String>? = null,
    @SerialName("category_id") val categoryId: Int? = null,
    @SerialName("status_id") val statusId: Int? = null,
    @SerialName("start_year") val startYear: Int? = null,
    @SerialName("end_year") val endYear: Int? = null,
)

@Serializable
class SearchRequest(
    val query: String,
    val searchBy: Int,
)

private const val POSTER_CDN = "https://s.anixmirai.com/posters/"
private val YEAR = Regex("""\d{4}""")
private val AGE_RATINGS = listOf(null, "0+", "6+", "12+", "16+", "18+")

internal class AnimeFields(
    val id: String,
    val title: String,
    val posterUrl: String?,
    val genre: String?,
    val status: Int,
    val backgroundUrl: String?,
    val description: String?,
)

internal fun Release.mappedFields(): AnimeFields = AnimeFields(
    id = id.toString(),
    title = titleRu?.takeIf { it.isNotBlank() }
        ?: titleOriginal?.takeIf { it.isNotBlank() }
        ?: throw Exception("Anixart release $id has no title"),
    posterUrl = image?.takeIf { it.isNotBlank() }
        ?: poster?.takeIf { it.isNotBlank() }?.let { "$POSTER_CDN$it.jpg" },
    genre = genres?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString()?.ifBlank { null },
    status = when (status?.id) {
        1 -> SAnime.COMPLETED
        2 -> SAnime.ONGOING
        // Anixart's "announced" has no equivalent on Anikku, the closest one is ONGOING.
        3 -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    },
    // Only a screenshot is guaranteed to be a wide image, so it is the only usable backdrop.
    backgroundUrl = screenshotImages.firstOrNull(),
    description = buildString {
        YEAR.find(this@mappedFields.year.orEmpty())?.value?.let { append("Год: $it\n") }
        this@mappedFields.category?.name?.let { append("Тип: $it\n") }
        this@mappedFields.studio?.takeIf { it.isNotBlank() }?.let { append("Студия: $it\n") }
        this@mappedFields.episodesTotal?.let { append("Эпизодов: $it\n") }
        this@mappedFields.grade?.takeIf { it > 0 }?.let {
            append("Оценка: ${String.format(Locale.ROOT, "%.2f", it)}")
            this@mappedFields.voteCount?.let { votes -> append(" ($votes голосов)") }
            append('\n')
        }
        this@mappedFields.ageRating?.let { AGE_RATINGS.getOrNull(it) }?.let { append("Возрастной рейтинг: $it\n") }
        if (isNotEmpty()) append('\n')
        append(this@mappedFields.description?.trim().orEmpty())
    }.trim().ifBlank { null },
)

fun Release.toSAnime(): SAnime = mappedFields().let { fields ->
    SAnime.create().apply {
        url = fields.id
        title = fields.title
        thumbnail_url = fields.posterUrl
        genre = fields.genre
        status = fields.status
        background_url = fields.backgroundUrl
        description = fields.description
    }
}

fun Release.toSAnimeOrNull(): SAnime? = runCatching { toSAnime() }.getOrNull()

internal val EPISODE_NUMBER = Regex("""(\d+(?:\.\d+)?)""")

internal fun ApiEpisode.number(): Float {
    val match = EPISODE_NUMBER.find(name.orEmpty().replace(',', '.'))
    if (match != null) return match.groupValues[1].toFloat()
    // `position` is 1-based on some players and 0-based on others.
    val position = position ?: 1
    return (if (position > 0) position else position + 1).toFloat()
}
