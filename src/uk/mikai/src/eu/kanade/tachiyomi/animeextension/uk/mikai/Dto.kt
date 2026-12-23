package eu.kanade.tachiyomi.animeextension.uk.mikai

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class AnimeListResponse(val result: List<AnimeCard> = emptyList())

@Serializable
class AnimeResponse(val result: AnimeDetail? = null)

@Serializable
class PlayerResponse(val result: Player? = null)

@Serializable
class AnimeCard(
    val ids: Ids? = null,
    val titles: Titles? = null,
    val images: Images? = null,
    val format: String? = null,
    val status: String? = null,
    val year: Int? = null,
    val episodes: Int? = null,
)

@Serializable
class AnimeDetail(
    val ids: Ids? = null,
    val titles: Titles? = null,
    val images: Images? = null,
    val description: String? = null,
    val format: String? = null,
    val status: String? = null,
    val season: String? = null,
    val year: Int? = null,
    val studio: String? = null,
    val episodes: EpisodesInfo? = null,
    val genres: List<ApiGenre> = emptyList(),
    val similar: List<AnimeCard> = emptyList(),
)

@Serializable
class Ids(
    val mikai: Int? = null,
    val slug: String? = null,
)

@Serializable
class Titles(
    val ua: String? = null,
    val english: String? = null,
    val original: String? = null,
)

@Serializable
class Images(
    val poster: Poster? = null,
    val uaPoster: UaPoster? = null,
)

@Serializable
class UaPoster(val images: Poster? = null)

@Serializable
class Poster(
    val big: ImageSet? = null,
    val medium: ImageSet? = null,
    val small: ImageSet? = null,
)

@Serializable
class ImageSet(
    val webp: String? = null,
    val jpg: String? = null,
)

@Serializable
class ApiGenre(
    val name: String? = null,
    val ua: String? = null,
)

@Serializable
class EpisodesInfo(
    val total: Int? = null,
    val aired: Int? = null,
    val localized: Int? = null,
)

@Serializable
class Player(val releases: List<PlayerRelease> = emptyList())

@Serializable
class PlayerRelease(
    val id: String,
    val kind: String? = null,
    val teams: List<Team> = emptyList(),
    val episodes: List<PlayerEpisode> = emptyList(),
)

@Serializable
class Team(val name: String? = null)

@Serializable
class PlayerEpisode(
    val number: Float? = null,
    val label: String? = null,
    val sources: List<PlayerSource> = emptyList(),
)

@Serializable
class PlayerSource(
    val provider: String? = null,
    @SerialName("embedUrl") val embedUrl: String? = null,
)

internal class AnimeFields(
    val url: String,
    val title: String,
    val posterUrl: String?,
    val genre: String?,
    val status: Int,
    val description: String?,
)

internal fun AnimeCard.mappedFields(): AnimeFields = AnimeFields(
    url = siteUrl(),
    title = displayTitle(),
    posterUrl = images?.bestPoster(),
    genre = null,
    status = statusOf(status),
    description = null,
)

internal fun AnimeDetail.mappedFields(): AnimeFields = AnimeFields(
    url = siteUrl(),
    title = displayTitle(),
    posterUrl = images?.bestPoster(),
    genre = genres.mapNotNull { it.ua ?: it.name }.joinToString().ifBlank { null },
    status = statusOf(status),
    description = buildString {
        this@mappedFields.year?.let { append("Рік: $it\n") }
        this@mappedFields.format?.uppercase()?.let { append("Формат: $it\n") }
        this@mappedFields.season?.let { append("Сезон: $it\n") }
        this@mappedFields.studio?.takeIf { it.isNotBlank() }?.let { append("Студія: $it\n") }
        this@mappedFields.episodes?.total?.let { append("Епізодів: $it\n") }
        if (isNotEmpty()) append('\n')
        append(this@mappedFields.description?.trim().orEmpty())
    }.trim().ifBlank { null },
)

fun AnimeCard.toSAnime(): SAnime = mappedFields().let { fields ->
    SAnime.create().apply {
        url = fields.url
        title = fields.title
        thumbnail_url = fields.posterUrl
        status = fields.status
    }
}

fun AnimeDetail.toSAnime(): SAnime = mappedFields().let { fields ->
    SAnime.create().apply {
        url = fields.url
        title = fields.title
        thumbnail_url = fields.posterUrl
        genre = fields.genre
        status = fields.status
        description = fields.description
    }
}

fun AnimeCard.toSAnimeOrNull(): SAnime? = runCatching { toSAnime() }.getOrNull()

internal fun AnimeCard.siteUrl(): String = "/anime/${ids?.mikai ?: throw Exception("Mikai item has no id")}-${ids.slug ?: "x"}"

internal fun AnimeDetail.siteUrl(): String = "/anime/${ids?.mikai ?: throw Exception("Mikai item has no id")}-${ids.slug ?: "x"}"

internal fun AnimeCard.displayTitle(): String = titles?.ua?.takeIf { it.isNotBlank() }
    ?: titles?.english?.takeIf { it.isNotBlank() }
    ?: titles?.original?.takeIf { it.isNotBlank() }
    ?: throw Exception("Mikai item ${ids?.mikai} has no title")

internal fun AnimeDetail.displayTitle(): String = titles?.ua?.takeIf { it.isNotBlank() }
    ?: titles?.english?.takeIf { it.isNotBlank() }
    ?: titles?.original?.takeIf { it.isNotBlank() }
    ?: throw Exception("Mikai item ${ids?.mikai} has no title")

internal fun Images.bestPoster(): String? {
    val poster = uaPoster?.images ?: poster ?: return null
    val set = poster.medium ?: poster.big ?: poster.small ?: return null
    return set.webp ?: set.jpg
}

internal fun statusOf(status: String?): Int = when (status?.lowercase()) {
    "finished" -> SAnime.COMPLETED
    "ongoing" -> SAnime.ONGOING
    "announce" -> SAnime.ONGOING
    else -> SAnime.UNKNOWN
}

internal fun String.titleIdFromUrl(): String = substringAfterLast('/').substringBefore('-').substringBefore('|')

internal fun Float.formatNumber(): String = toString().removeSuffix(".0")

fun PlayerRelease.groupTitle(): String {
    val teams = teams.mapNotNull { it.name }.joinToString(" + ").ifBlank { "Mikai" }
    return if (kind == "sub") "$teams · Субтитри" else "$teams · Озвучення"
}
