package eu.kanade.tachiyomi.multisrc.jellyfin

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.formatBytes
import keiyoushi.utils.tryParse
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.apache.commons.text.StringSubstitutor
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable(with = ItemTypeSerializer::class)
enum class ItemType {
    BoxSet,
    Movie,
    Season,
    Series,
    Episode,
    Folder,
    Other,
    ;

    companion object {
        fun fromString(value: String): ItemType = entries.find { it.name.equals(value, ignoreCase = true) } ?: Other
    }
}

object ItemTypeSerializer : KSerializer<ItemType> {
    override val descriptor = PrimitiveSerialDescriptor("ItemType", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ItemType) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder) = ItemType.fromString(decoder.decodeString())
}

@Serializable
class ItemListDto(
    val items: List<ItemDto> = emptyList(),
    val totalRecordCount: Int = 0,
)

@Serializable
class LoginRequestDto(
    val username: String,
    val pw: String,
)

@Serializable
class LoginDto(
    val accessToken: String,
    val sessionInfo: LoginSessionDto,
) {
    @Serializable
    class LoginSessionDto(val userId: String)
}

@Serializable
class MediaDto(
    val name: String? = null,
    val size: Long? = null,
    val id: String? = null,
    val container: String? = null,
    val mediaStreams: List<MediaStreamDto>? = null,
)

@Serializable
class MediaStreamDto(
    val type: String? = null,
    val codec: String? = null,
    val displayTitle: String? = null,
    val language: String? = null,
    val title: String? = null,
    val bitRate: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val isExternal: Boolean? = null,
    val deliveryUrl: String? = null,
    val index: Int? = null,
) {
    fun isType(value: String) = type.equals(value, ignoreCase = true)

    /** The English name of the [language], or the [title] when the stream has no language. */
    @Suppress("DEPRECATION")
    fun languageName(): String? = language?.let { code -> Locale(code).getDisplayLanguage(Locale.ENGLISH).ifEmpty { code } }
        ?.replaceFirstChar { it.titlecase(Locale.ENGLISH) }
        ?: title?.replaceFirstChar { it.titlecase(Locale.ENGLISH) }
}

@Serializable
class ItemDto(
    val name: String,
    val id: String,
    val type: ItemType? = ItemType.Other,
    val path: String? = null,
    val imageTags: ImageDto? = ImageDto(),
    val seriesName: String? = null,
    val seasonName: String? = null,
    val status: String? = null,
    val overview: String? = null,
    val genres: List<String>? = null,
    val studios: List<StudioDto>? = null,
    val originalTitle: String? = null,
    val sortName: String? = null,
    val indexNumber: Int? = null,
    val parentIndexNumber: Int? = null,
    val premiereDate: String? = null,
    val productionYear: Int? = null,
    val communityRating: Float? = null,
    val criticRating: Float? = null,
    val officialRating: String? = null,
    val productionLocations: List<String>? = null,
    val tags: List<String>? = null,
    val taglines: List<String>? = null,
    val people: List<PersonDto>? = null,
    val runTimeTicks: Long? = null,
    val dateCreated: String? = null,
    val mediaSources: List<MediaDto>? = null,
    val backdropImageTags: List<String>? = null,
) {
    @Serializable
    class ImageDto(val primary: String? = null)

    @Serializable
    class StudioDto(val name: String)

    @Serializable
    class PersonDto(val name: String, val type: String)

    /** The URL is the item ID, with the type after a `#`: the server and user come from the source when it is used. */
    fun toSAnime(baseUrl: String): SAnime = SAnime.create().apply {
        val typeFragment = when (type) {
            ItemType.Movie -> "movie"
            ItemType.BoxSet -> "boxSet"
            ItemType.Series -> "series"
            else -> null
        }
        url = if (typeFragment != null) "$id#$typeFragment" else id
        thumbnail_url = imageTags?.primary?.getImageUrl(baseUrl, id)
        title = name
        description = buildDescription()
        genre = genres?.joinToString()
        val directors = people?.filter { it.type.equals("Director", ignoreCase = true) }?.map { it.name }
        val writers = people?.filter { it.type.equals("Writer", ignoreCase = true) }?.map { it.name }
        author = directors?.takeIf { it.isNotEmpty() }?.joinToString() ?: studios?.joinToString { it.name }
        artist = writers?.takeIf { it.isNotEmpty() }?.joinToString()
        status = if (type == ItemType.Movie) SAnime.COMPLETED else this@ItemDto.status.parseStatus()
    }

    fun toSEpisode(
        baseUrl: String,
        showThumbnails: Boolean,
        showSummary: Boolean,
        episodeTemplate: String,
    ): SEpisode = SEpisode.create().apply {
        val isMovie = type == ItemType.Movie
        val runtimeInSec = runTimeTicks?.div(10_000_000)
        val size = mediaSources?.firstOrNull()?.size?.formatBytes()?.takeIf { it.isNotEmpty() }
        val runTime = runtimeInSec?.formatSeconds()
        val values = mapOf(
            "title" to if (isMovie) "Movie" else this@ItemDto.name,
            "originalTitle" to (originalTitle ?: ""),
            "sortTitle" to (sortName ?: ""),
            "type" to (type?.name ?: ""),
            "typeShort" to (type?.name?.replace("Episode", "Ep.") ?: ""),
            "seriesTitle" to (seriesName ?: ""),
            "seasonTitle" to (seasonName ?: ""),
            "season" to if (isMovie) "" else (parentIndexNumber?.toString() ?: ""),
            "seasonShort" to if (isMovie) "" else (parentIndexNumber?.let { "S$it " } ?: ""),
            "seasonLong" to if (isMovie) "" else (parentIndexNumber?.let { "Season $it " } ?: ""),
            "number" to if (isMovie) "" else (indexNumber?.toString() ?: ""),
            "numberShort" to if (isMovie) "" else (indexNumber?.let { "Ep. $it" } ?: ""),
            "createdDate" to (dateCreated?.substringBefore("T") ?: ""),
            "releaseDate" to (premiereDate?.substringBefore("T") ?: ""),
            "size" to (size ?: ""),
            "sizeBytes" to (mediaSources?.firstOrNull()?.size?.toString() ?: ""),
            "runtime" to (runTime ?: ""),
            "runtimeS" to (runtimeInSec?.toString() ?: ""),
        )
        name = StringSubstitutor(values, "{", "}").setDisableSubstitutionInValues(true).replace(episodeTemplate).trim().removeSuffix("-").removePrefix("-").trim()
        url = id
        scanlator = listOfNotNull(size, runTime).joinToString(" • ")

        // SimpleDateFormat is not thread-safe and library updates fetch episodes of several titles at once
        date_upload = synchronized(dateFormat) { dateFormat.tryParse(premiereDate) }
        indexNumber?.let { episode_number = it.toFloat() }
        if (isMovie) episode_number = 1F

        if (showThumbnails) {
            preview_url = if (isMovie) {
                backdropImageTags?.firstOrNull()?.getBackdropImageUrl(baseUrl, id)
            } else {
                imageTags?.primary?.getImageUrl(baseUrl, id)
            }
        }
        if (showSummary && !isMovie) {
            summary = overview?.stripHtml()
        }
    }

    private fun buildDescription(): String = buildString {
        overview?.stripHtml()?.let {
            append(it)
            append("\n\n")
        }
        productionYear?.let { append("📅 Year: $it\n") }
        communityRating?.let { append("⭐ Rating: ${"%.1f".format(Locale.ROOT, it)}\n") }
        criticRating?.let { append("🍅 Critic Rating: ${"%.1f".format(Locale.ROOT, it)}\n") }
        officialRating?.let { append("🔞 Rating: $it\n") }
        val studioNames = studios?.map { it.name }?.filter { it.isNotBlank() }
        if (!studioNames.isNullOrEmpty()) {
            append("🏢 Studio: ${studioNames.joinToString()}\n")
        }
        productionLocations?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
            append("🌐 Country: $it\n")
        }
        mediaSources?.firstOrNull()?.let { source ->
            source.container?.let { append("📦 Container: ${it.uppercase(Locale.ENGLISH)}\n") }
            val streams = source.mediaStreams ?: return@let

            val videoInfo = streams.filter { it.isType("Video") }.joinToString { stream ->
                buildString {
                    if (stream.width != null && stream.height != null) {
                        append("${stream.width}x${stream.height}")
                    }
                    stream.codec?.let {
                        if (isNotEmpty()) append(" ")
                        append(it.uppercase(Locale.ENGLISH))
                    }
                }
            }
            if (videoInfo.isNotBlank()) append("🎥 Video: $videoInfo\n")

            val audioInfo = streams.filter { it.isType("Audio") }.joinToString { stream ->
                buildString {
                    stream.languageName()?.takeIf { it.isNotBlank() }?.let(::append)
                    stream.codec?.let {
                        if (isNotEmpty()) {
                            append(" (${it.uppercase(Locale.ENGLISH)})")
                        } else {
                            append(it.uppercase(Locale.ENGLISH))
                        }
                    }
                }
            }
            if (audioInfo.isNotBlank()) append("🔊 Audio: $audioInfo\n")

            val subtitleInfo = streams.filter { it.isType("Subtitle") }
                .mapNotNull { it.languageName() }
                .distinct()
                .joinToString()
            if (subtitleInfo.isNotBlank()) append("💬 Subtitles: $subtitleInfo\n")
        }
        if (!tags.isNullOrEmpty()) {
            append("\n🏷️ Tags: ${tags.joinToString()}\n")
        }
        if (!taglines.isNullOrEmpty()) {
            append("\n💬 ${taglines.joinToString("\n💬 ")}\n")
        }
    }.trim()

    private fun String?.parseStatus(): Int = when (this?.lowercase()) {
        "ended" -> SAnime.COMPLETED
        "continuing" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    private fun String.stripHtml() = replace("<br>", "\n").replace(HTML_TAG_REGEX, "")

    private fun Long.formatSeconds(): String {
        val minutes = this / 60
        val hours = minutes / 60
        val seconds = this % 60
        val remainingMinutes = minutes % 60
        return "${if (hours > 0) "${hours}h " else ""}${if (remainingMinutes > 0) "${remainingMinutes}m " else ""}${seconds}s".trim()
    }

    companion object {
        private val HTML_TAG_REGEX = Regex("<[^>]*>")

        private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}
