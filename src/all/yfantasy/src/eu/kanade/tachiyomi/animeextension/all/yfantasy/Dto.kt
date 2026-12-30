package eu.kanade.tachiyomi.animeextension.all.yfantasy

import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.serialization.Serializable
import java.util.Locale

/** A video of the feed, which lists every published video with its public segment. */
@Serializable
class FeedItemDto(
    val id: String,
    private val title: String,
    val tags: List<String> = emptyList(),
    val publishedAt: String? = null,
    val collection: CollectionRefDto? = null,
    private val hiddenSegmentCount: Int = 0,
    val publicSegment: SegmentDto? = null,
) {
    /** Some videos have no title upstream, so the id, which is also the site slug, stands in. */
    val displayTitle: String
        get() = title.ifEmpty { id }

    /** The feed only carries the public segment, the hidden ones are known by their id alone. */
    val segments: List<SegmentDto>
        get() = listOfNotNull(publicSegment) +
            (1..hiddenSegmentCount).map { SegmentDto(id = segmentId(id, it), segmentIndex = it) }

    fun toSAnime() = createSAnime(id, displayTitle, tags, publicSegment, collection?.name)
}

@Serializable
class FeedDto(
    val items: List<FeedItemDto>,
)

@Serializable
class CollectionRefDto(
    val name: String,
)

/**
 * A video of the catalog or of a guest session. Both list every segment and whether a guest can
 * unlock it, but only the session carries the signed urls, which expire.
 */
@Serializable
class AnimeDto(
    val videoId: String,
    private val title: String,
    private val tags: List<String> = emptyList(),
    private val currentSegment: SegmentDto? = null,
    private val hiddenSegments: List<SegmentDto> = emptyList(),
) {
    val segments: List<SegmentDto>
        get() = listOfNotNull(currentSegment) + hiddenSegments

    fun toSAnime() = createSAnime(videoId, title.ifEmpty { videoId }, tags, currentSegment, collection = null)
}

@Serializable
class SegmentDto(
    val id: String,
    val segmentIndex: Int,
    private val locked: Boolean? = null,
    val imageUrl: String? = null,
    val signedUrl: String? = null,
    val fallbackUrl: String? = null,
    val speechLanguage: String? = null,
    val audioLanguages: List<String> = emptyList(),
) {
    /** The public segment carries no lock state, as it is never locked. */
    val isLocked: Boolean
        get() = locked == true

    fun toSEpisode() = SEpisode.create().apply {
        url = id
        name = "Episode ${segmentIndex + 1}" + if (isLocked) " 🔒" else ""
        episode_number = (segmentIndex + 1).toFloat()
    }
}

@Serializable
class CollectionDto(
    val name: String,
    val items: List<CollectionItemDto> = emptyList(),
)

@Serializable
class CollectionItemDto(
    val videoId: String,
    private val title: String,
    private val tags: List<String> = emptyList(),
    private val thumbnailUrl: String? = null,
    val episodeNumber: Int? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = videoId
        title = this@CollectionItemDto.title.ifEmpty { videoId }
        thumbnail_url = thumbnailUrl
        genre = tags.joinToString()
    }
}

@Serializable
class AuthRequestDto(
    private val token: String,
    private val language: String,
)

@Serializable
class AuthDto(
    val sessionToken: String,
)

@Serializable
class RateLimitDto(
    val retryAfterSeconds: Int? = null,
)

@Serializable
class ClaimRequestDto(
    private val videoId: String,
    private val segmentId: String,
)

@Serializable
class ContinueDto(
    val outcome: String? = null,
)

fun segmentId(videoId: String, segmentIndex: Int) = "${videoId}_segment_$segmentIndex"

private fun createSAnime(
    videoId: String,
    title: String,
    tags: List<String>,
    segment: SegmentDto?,
    collection: String?,
) = SAnime.create().apply {
    url = videoId
    this.title = title
    thumbnail_url = segment?.imageUrl
    genre = tags.joinToString()
    description = buildString {
        collection?.let { appendLine("Collection: $it") }
        segment?.speechLanguage?.let { appendLine("Speech language: ${it.toLanguageName()}") }
        segment?.audioLanguages?.takeIf { it.isNotEmpty() }?.let { languages ->
            appendLine("Audio languages: ${languages.joinToString { it.toLanguageName() }}")
        }
    }.trim().ifEmpty { null }
    initialized = true
    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
}

/** Turns a language code such as `zh` into `Chinese`, keeping the code when it is unknown. */
fun String.toLanguageName(): String = Locale.forLanguageTag(this).getDisplayLanguage(Locale.ENGLISH).ifEmpty { this }
