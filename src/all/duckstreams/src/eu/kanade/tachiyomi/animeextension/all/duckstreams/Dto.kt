@file:Suppress("SpellCheckingInspection")

package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.apache.commons.text.StringSubstitutor
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
data class CatalogListDto(
    val hasMore: Boolean? = null,
    val metas: List<MetaDto>? = null,
)

@Serializable
data class MetaResultDto(
    val meta: MetaDto? = null,
)

class ObjectToListSerializer<T : Any>(
    tSerializer: KSerializer<T>,
) : JsonTransformingSerializer<List<T>>(ListSerializer(tSerializer)) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        JsonNull, is JsonArray -> element
        is JsonPrimitive, is JsonObject -> JsonArray(listOf(element))
    }
}

/**
 * Providers return aliases either as plain strings or as localized objects such as
 * `{"language": "heb", "name": "..."}`. Normalize both shapes to alias labels so one
 * provider's alias shape cannot fail the whole catalog/metadata decode.
 */
object AliasListSerializer : JsonTransformingSerializer<List<String>>(ListSerializer(String.serializer())) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val items = when (element) {
            JsonNull -> return JsonArray(emptyList())
            is JsonArray -> element
            else -> JsonArray(listOf(element))
        }
        return JsonArray(items.mapNotNull(::aliasLabel).map(::JsonPrimitive))
    }

    private fun aliasLabel(element: JsonElement): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        is JsonObject -> ALIAS_LABEL_FIELDS.firstNotNullOfOrNull { field ->
            (element[field] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        }
        else -> null
    }

    private val ALIAS_LABEL_FIELDS = listOf("name", "title", "label")
}

internal fun defaultFetchTypeForMediaType(type: String, hasSeason: Boolean = false): FetchType {
    val normalized = normalizeCatalogMediaType(type) ?: type
    return if (normalized == "series" && !hasSeason) FetchType.Seasons else FetchType.Episodes
}

@Serializable
data class AppExtrasDto(
    val seasonPosters: Map<String, String>? = null,
)

@Serializable
data class MetaDto(
    val id: String = "",
    val imdbId: String? = null,
    @SerialName("imdb_id")
    val imdbIdSnake: String? = null,
    val type: String = "",
    val name: String = "",
    @Serializable(with = AliasListSerializer::class)
    val aliases: List<String>? = null,
    val poster: String? = null,
    val background: String? = null,

    // Details
    val description: String? = null,
    val genres: List<String>? = null,
    @Serializable(with = ObjectToListSerializer::class)
    val director: List<String>? = null,
    @Serializable(with = ObjectToListSerializer::class)
    val writer: List<String>? = null,
    @Serializable(with = ObjectToListSerializer::class)
    val networks: List<String>? = null,
    val cast: List<String>? = null,
    val releaseInfo: String? = null,
    val status: String? = null,
    val imdbRating: JsonElement? = null,

    // Episodes & Seasons
    val videos: List<VideoDto>? = null,
    @SerialName("app_extras")
    val appExtras: AppExtrasDto? = null,
) {
    fun resolvedAuthor(): String? = (
        director?.takeIf { it.isNotEmpty() }
            ?: writer?.takeIf { it.isNotEmpty() }
            ?: networks?.takeIf { it.isNotEmpty() }
        )?.take(5)?.joinToString()?.takeIf(String::isNotBlank)

    fun resolvedStatus(): Int {
        val rawStatus = this@MetaDto.status?.trim()?.lowercase(Locale.ROOT)
        when (rawStatus) {
            "ended", "completed", "canceled", "cancelled", "released" -> return SAnime.COMPLETED
            "continuing", "returning series", "ongoing", "airing", "in production" -> return SAnime.ONGOING
        }
        val release = releaseInfo?.trim().orEmpty()
        return when {
            release.isEmpty() -> SAnime.UNKNOWN
            release.last().isDigit() -> SAnime.COMPLETED
            release.endsWith("-") || release.endsWith("–") -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    fun toSAnime(): SAnime = SAnime.create().apply {
        val normalizedType = normalizeCatalogMediaType(type) ?: type
        title = name
        url = mediaUrl(MediaUrl(normalizedType, type, id))
        thumbnail_url = poster
        background_url = background ?: poster

        genre = genres?.joinToString()
        author = resolvedAuthor()
        artist = cast?.take(5)?.joinToString()?.takeIf(String::isNotBlank)
        description = metadataDescription(this@MetaDto.description, releaseInfo, imdbRating)
        status = resolvedStatus()

        fetch_type = defaultFetchTypeForMediaType(type)
    }
}

@Serializable
data class VideoDto(
    val id: String = "",
    val title: String? = null,
    val name: String? = null,
    val episode: Int? = null,
    val released: String? = null,
    val available: Boolean? = null,

    val season: Int? = null,
    val description: String? = null,
    val overview: String? = null,
    val thumbnail: String? = null,
    val runtime: String? = null,
    val isFiller: Boolean? = null,
    val isMixedFiller: Boolean? = null,
    val isRecap: Boolean? = null,
) {
    fun toSEpisode(
        episodeTemplate: String,
        scanlatorTemplate: String,
        type: String,
    ): SEpisode = SEpisode.create().apply {
        val values = mapOf(
            "name" to (this@VideoDto.title?.takeNotBlank() ?: this@VideoDto.name ?: ""),
            "episodeNumber" to (this@VideoDto.episode ?: 1),
            "seasonNumber" to (this@VideoDto.season ?: 1),
            "description" to (this@VideoDto.overview?.takeNotBlank() ?: this@VideoDto.description ?: ""),
        )
        val sub = StringSubstitutor(values, "{", "}")

        url = mediaUrl(MediaUrl(normalizeCatalogMediaType(type) ?: type, type, id))
        name = sub.replace(episodeTemplate).trim()
        scanlator = sub.replace(scanlatorTemplate).trim().takeNotBlank()
        summary = episodeSummary(this@VideoDto)
        preview_url = thumbnail
        episode_number = episode?.toFloat() ?: 1F
        date_upload = parseReleaseDateMillis(released) ?: 0L
    }
}

/** Builds the episode summary from the provider's overview plus available episode metadata. */
internal fun episodeSummary(video: VideoDto): String? {
    val description = video.overview?.takeNotBlank() ?: video.description?.takeNotBlank()
    val metadata = buildList {
        video.runtime?.takeNotBlank()?.let { add("Runtime: $it") }
        val tags = buildList {
            if (video.isFiller == true) add("Filler")
            if (video.isMixedFiller == true) add("Mixed filler")
            if (video.isRecap == true) add("Recap")
        }
        if (tags.isNotEmpty()) add("Tags: ${tags.joinToString()}")
    }.joinToString("\n")
    return listOfNotNull(description, metadata.takeIf(String::isNotBlank))
        .joinToString("\n\n")
        .takeIf(String::isNotBlank)
}

/** Parses Stremio/TMDB release timestamps (UTC) into epoch millis. */
internal fun parseReleaseDateMillis(raw: String?): Long? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return RELEASE_DATE_FORMATS.firstNotNullOfOrNull { pattern ->
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }.tryParse(value).takeIf { it > 0L }
    }
}

private val RELEASE_DATE_FORMATS = listOf(
    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
    "yyyy-MM-dd'T'HH:mm:ss'Z'",
    "yyyy-MM-dd",
)

@Serializable
data class SubtitleResultDto(
    val subtitles: List<SubtitleDto>? = null,
) {
    @Serializable
    data class SubtitleDto(
        val url: String? = null,
        val lang: String? = null,
        val language: String? = null,
        val label: String? = null,
        val subtitleFileName: String? = null,
        val forced: Boolean? = null,
        val hearingImpaired: Boolean? = null,
    )
}

@Serializable
data class StreamResultDto(
    val streams: List<StreamDto> = emptyList(),
)

@Serializable
data class StreamDto(
    val name: String? = null,
    val description: String? = null,
    val title: String? = null,
    val quality: JsonElement? = null,
    val duration: JsonElement? = null,

    // Torrent
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String>? = null,

    // Http stream
    val url: String? = null,
    val behaviorHints: BehaviorHintDto? = null,
    val streamData: StreamDataDto? = null,

    // Subtitles attached to the release by the stream addon
    val subtitles: List<SubtitleResultDto.SubtitleDto>? = null,
) {
    fun toVideo(serverUrl: String?, hosterData: String): Video? {
        val (type, id) = hosterData.split("-", limit = 2)
        val videoData = VideoData(
            type = type,
            id = id,
            videoHash = behaviorHints?.videoHash,
            videoSize = behaviorHints?.videoSize,
            filename = behaviorHints?.filename,
        )

        val headers = behaviorHints?.proxyHeaders?.request?.toHeaders()

        val videoName = buildString {
            name?.let {
                appendLine(it.replace("\n", " "))
            }
            append(description ?: title ?: "")
        }.trim().ifBlank { "Video" }

        if (url?.isNotEmpty() == true) {
            return Video(
                videoTitle = videoName,
                videoUrl = url,
                headers = headers,
                internalData = videoData.toJsonString(),
            )
        }

        if (infoHash?.isNotEmpty() == true) {
            val url = if (serverUrl?.isNotEmpty() == true) {
                serverUrl.toHttpUrl().newBuilder().apply {
                    addPathSegment(infoHash)
                    addPathSegment((fileIdx ?: -1).toString())

                    sources?.forEach { tracker ->
                        addQueryParameter("tr", tracker)
                    }
                }.build().toString()
            } else {
                buildString {
                    append("magnet:?xt=urn:btih:$infoHash")

                    sources?.forEach { tracker ->
                        append("&tr=${tracker.urlEncode()}")
                    }

                    if (fileIdx?.equals(-1)?.not() == true) {
                        append("&index=$fileIdx")
                    }
                }
            }

            return Video(
                videoTitle = videoName,
                videoUrl = url,
                internalData = videoData.toJsonString(),
            )
        }

        return null
    }

    internal fun toPlayableStreamUrl(): String? {
        val httpUrl = url?.trim()?.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
        if (httpUrl != null) return httpUrl

        val hash = infoHash?.trim()?.takeIf { INFO_HASH_REGEX.matches(it) } ?: return null
        return buildString {
            append("magnet:?xt=urn:btih:")
            append(hash)
            (streamData?.torrent?.fileIdx ?: fileIdx)?.takeIf { it >= 0 }?.let { append("&index=$it") }
            (behaviorHints?.filename ?: name ?: title)?.takeIf { it.isNotBlank() }?.let {
                append("&dn=")
                append(it.urlEncode())
            }
            sources.orEmpty().forEach { source ->
                val tracker = source.removePrefix("tracker:").removePrefix("dht:")
                if (tracker.startsWith("udp://") || tracker.startsWith("http://") ||
                    tracker.startsWith("https://") || tracker.startsWith("ws://")
                ) {
                    append("&tr=")
                    append(tracker.urlEncode())
                }
            }
        }
    }

    @Serializable
    data class StreamDataDto(
        val indexer: String? = null,
        val filename: String? = null,
        val folderName: String? = null,
        val parsedFile: ParsedFileDto? = null,
        val torrent: TorrentDto? = null,
    ) {
        @Serializable
        data class ParsedFileDto(
            val releaseGroup: String? = null,
            val episodes: JsonElement? = null,
            val seasonPack: Boolean? = null,
        )

        @Serializable
        data class TorrentDto(
            val fileIdx: Int? = null,
            val title: String? = null,
        )
    }

    @Serializable
    data class BehaviorHintDto(
        val proxyHeaders: ProxyHeaderDto? = null,
        val filename: String? = null,
        val videoHash: String? = null,
        val videoSize: Long? = null,
    ) {
        @Serializable
        data class ProxyHeaderDto(
            val request: Map<String, String>? = null,
        )
    }

    companion object {
        private val INFO_HASH_REGEX = Regex("(?i)(?:[0-9a-f]{40}|[a-z2-7]{32})")
    }
}

@Serializable
data class VideoData(
    val type: String,
    val id: String,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val filename: String? = null,
)
