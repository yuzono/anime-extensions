package aniyomi.lib.playlistutils

import eu.kanade.tachiyomi.animesource.model.Track
import keiyoushi.utils.UrlUtils
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class HlsMediaEntry(
    val type: String,
    val groupId: String?,
    val line: String,
    val attributes: Map<String, String>,
    val track: Track?,
)

/**
 * A video variant (`#EXT-X-STREAM-INF`) of an HLS master playlist.
 *
 * @property url absolute URL of the variant's media playlist
 * @property attributes the variant's attribute list, such as `BANDWIDTH`, `RESOLUTION` or `CODECS`
 * @property audioTracks renditions of the AUDIO group the variant references
 * @property subtitleTracks renditions of the SUBTITLES group the variant references
 */
class HlsVariant internal constructor(
    val url: String,
    val attributes: Map<String, String>,
    val audioTracks: List<Track>,
    val subtitleTracks: List<Track>,
    private val streamInfLine: String? = null,
    private val headerLines: List<String> = emptyList(),
    private val mediaEntries: List<HlsMediaEntry> = emptyList(),
) {
    constructor(
        url: String,
        attributes: Map<String, String>,
        audioTracks: List<Track>,
        subtitleTracks: List<Track>,
    ) : this(url, attributes, audioTracks, subtitleTracks, null)

    internal val needsMasterPlaylist: Boolean
        get() = streamInfLine != null && (mediaEntries.isNotEmpty() || headerLines.any { line -> MASTER_ONLY_TAGS.any(line::startsWith) })

    /**
     * Builds a single-variant HLS master playlist with `#EXT-X-STREAM-INF` before `#EXT-X-MEDIA`
     * so FFmpeg seeds `format.start_time` from the video stream rather than a delayed audio track.
     */
    internal fun buildMasterPlaylist(defaultAudio: ((Track) -> Boolean)? = null): String? {
        val streamInf = streamInfLine ?: return null
        val orderedMedia = applyDefaultAudio(mediaEntries, defaultAudio)
        return buildString {
            appendLine("#EXTM3U")
            headerLines.forEach(::appendLine)
            appendLine(streamInf)
            appendLine(url)
            orderedMedia.forEach { appendLine(it.line) }
        }
    }
}

/**
 * Parses the video variants of an HLS master playlist, or returns null for a media playlist.
 *
 * Audio-only variants are skipped. A variant only gets the renditions of the AUDIO/SUBTITLES group
 * it references; variants without a known group, and renditions of groups no variant references,
 * get every rendition of that type. Relative URIs are resolved against [playlistUrl], while
 * absolute URLs are kept byte-for-byte so signed URLs are never re-encoded. Audio renditions are
 * ordered by DEFAULT, then AUTOSELECT, keeping their playlist order within each priority.
 */
fun parseHlsMasterPlaylist(playlistUrl: String, masterPlaylist: String): List<HlsVariant>? {
    val cleaned = masterPlaylist.removePrefix("\uFEFF")
    if (PLAYLIST_SEPARATOR !in cleaned) return null

    val headerLines = mutableListOf<String>()
    val mediaEntries = mutableListOf<HlsMediaEntry>()
    val rawStreams = mutableListOf<Triple<String, Map<String, String>, String>>()
    var pendingStream: Pair<String, Map<String, String>>? = null

    for (rawLine in cleaned.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line == "#EXTM3U" || line.startsWith(IFRAME_STREAM_TAG)) continue
        when {
            line.startsWith(PLAYLIST_SEPARATOR) -> pendingStream = line to line.substringAfter(':').hlsAttributes()
            line.startsWith(MEDIA_TAG) -> {
                val attrs = line.substringAfter(':').hlsAttributes()
                val type = attrs["TYPE"] ?: continue
                val uri = attrs["URI"]?.let { resolveHlsUri(it, playlistUrl) }
                mediaEntries += HlsMediaEntry(
                    type = type,
                    groupId = attrs["GROUP-ID"],
                    line = resolveTagUri(line, playlistUrl),
                    attributes = attrs,
                    track = uri?.let { Track(it, attrs["NAME"] ?: attrs["LANGUAGE"] ?: attrs["GROUP-ID"] ?: type) },
                )
            }
            line.startsWith("#EXT") -> headerLines += resolveTagUri(line, playlistUrl)
            line.startsWith('#') -> Unit
            pendingStream != null -> {
                rawStreams += Triple(pendingStream.first, pendingStream.second, line)
                pendingStream = null
            }
        }
    }

    val referencedByType = MEDIA_TYPES.associateWith { type ->
        rawStreams.mapNotNullTo(mutableSetOf()) { (_, attrs, _) -> attrs[type]?.takeUnless { it == "NONE" } }
    }
    val audioTracks = renditionTracks("AUDIO", mediaEntries, referencedByType["AUDIO"].orEmpty())
    val subtitleTracks = renditionTracks("SUBTITLES", mediaEntries, referencedByType["SUBTITLES"].orEmpty())

    return rawStreams.mapNotNull { (streamLine, attrs, uri) ->
        val codecs = attrs["CODECS"]
        if (!codecs.isNullOrBlank() && codecs.split(',').all { it.trim().substringBefore('.') in AUDIO_CODECS }) {
            return@mapNotNull null
        }
        val resolvedUrl = resolveHlsUri(uri, playlistUrl) ?: return@mapNotNull null
        val (effectiveLine, variantMedia) = selectMediaForVariant(streamLine, attrs, mediaEntries, referencedByType)
        HlsVariant(
            url = resolvedUrl,
            attributes = attrs,
            audioTracks = audioTracks(attrs["AUDIO"]),
            subtitleTracks = subtitleTracks(attrs["SUBTITLES"]),
            streamInfLine = effectiveLine,
            headerLines = headerLines,
            mediaEntries = variantMedia,
        )
    }
}

private fun renditionTracks(type: String, entries: List<HlsMediaEntry>, referenced: Set<String>): (String?) -> List<Track> {
    val ofType = entries.filter { it.type == type }.let { if (type == "AUDIO") sortAudioEntries(it) else it }
    fun List<HlsMediaEntry>.toTracks() = mapNotNull(HlsMediaEntry::track).distinctBy(Track::url)
    val all = ofType.toTracks()
    val byGroup = ofType.mapNotNullTo(mutableSetOf(), HlsMediaEntry::groupId)
        .filter { it in referenced }
        .associateWith { group -> (ofType.filter { it.groupId == group } + ofType.filter { it.groupId !in referenced }).toTracks() }
    return { group -> group?.let(byGroup::get) ?: all }
}

private fun selectMediaForVariant(
    streamLine: String,
    attrs: Map<String, String>,
    allEntries: List<HlsMediaEntry>,
    referencedByType: Map<String, Set<String>>,
): Pair<String, List<HlsMediaEntry>> {
    var effectiveLine = streamLine
    val selected = mutableListOf<HlsMediaEntry>()
    for (type in MEDIA_TYPES) {
        val group = attrs[type]
        if (group == "NONE") continue
        val ofType = allEntries.filter { it.type == type }.let { if (type == "AUDIO") sortAudioEntries(it) else it }
        if (ofType.isEmpty()) continue

        val direct = group?.let { g -> ofType.filter { it.groupId == g } }.orEmpty()
        if (direct.isNotEmpty()) {
            selected += direct
            continue
        }
        val referenced = referencedByType[type].orEmpty()
        val fallbackGroup = ofType.firstOrNull { it.groupId != null && it.groupId !in referenced }?.groupId
            ?: if (group != null) ofType.firstOrNull()?.groupId else null
        if (fallbackGroup != null) {
            effectiveLine = rewriteHlsTag(
                effectiveLine,
                transform = { key, _, _ -> if (key == type) fallbackGroup else null },
                append = mapOf(type to "\"$fallbackGroup\""),
            )
            selected += ofType.filter { it.groupId == fallbackGroup }
        }
    }
    return effectiveLine to selected
}

private fun sortAudioEntries(entries: List<HlsMediaEntry>) = entries.sortedWith(
    compareByDescending<HlsMediaEntry> { it.attributes["DEFAULT"] == "YES" }
        .thenByDescending { it.attributes["AUTOSELECT"] == "YES" },
)

private fun applyDefaultAudio(entries: List<HlsMediaEntry>, defaultAudio: ((Track) -> Boolean)?): List<HlsMediaEntry> {
    if (defaultAudio == null) return entries
    val audio = entries.filter { it.type == "AUDIO" }
    val preferred = audio.firstOrNull { it.track != null && defaultAudio(it.track) } ?: return entries
    val reordered = buildList {
        add(preferred.withDefault(true))
        audio.filter { it !== preferred }.forEach { add(it.withDefault(false)) }
    }
    return reordered + entries.filter { it.type != "AUDIO" }
}

private fun HlsMediaEntry.withDefault(isDefault: Boolean): HlsMediaEntry {
    val updated = if (isDefault) {
        rewriteHlsTag(
            line,
            transform = { key, _, _ -> if (key == "DEFAULT" || key == "AUTOSELECT") "YES" else null },
            append = mapOf("DEFAULT" to "YES", "AUTOSELECT" to "YES"),
        )
    } else {
        rewriteHlsTag(line, transform = { key, _, _ -> if (key == "DEFAULT") "NO" else null })
    }
    return HlsMediaEntry(type, groupId, updated, attributes, track)
}

private fun resolveTagUri(line: String, playlistUrl: String): String = rewriteHlsTag(
    line,
    transform = { key, value, quoted -> if (key == "URI" && quoted) resolveHlsUri(value, playlistUrl) else null },
)

/** Rewrites or appends attributes on an `#EXT-X-...:` tag line without matching inside quoted values. */
private fun rewriteHlsTag(
    line: String,
    transform: (key: String, value: String, quoted: Boolean) -> String? = { _, _, _ -> null },
    append: Map<String, String> = emptyMap(),
): String {
    val colon = line.indexOf(':')
    if (colon < 0) return line
    val seen = mutableSetOf<String>()
    val body = HLS_ATTRIBUTE_REGEX.replace(line.substring(colon + 1)) { match ->
        val key = match.groupValues[1]
        seen += key
        val quoted = match.groups[2] != null
        val value = match.groups[2]?.value ?: match.groupValues[3]
        when (val next = transform(key, value, quoted)) {
            null -> match.value
            else -> if (quoted) "$key=\"$next\"" else "$key=$next"
        }
    }
    val extra = append.entries.filter { (key, _) -> key !in seen }.joinToString("") { (k, v) -> ",$k=$v" }
    return line.substring(0, colon + 1) + body + extra
}

/** Parses an HLS attribute list, which may be in any order and contain quoted commas. */
private fun String.hlsAttributes(): Map<String, String> = HLS_ATTRIBUTE_REGEX.findAll(this).associate {
    it.groupValues[1] to (it.groups[2]?.value ?: it.groupValues[3].trim())
}

/** Resolves relative URIs against [playlistUrl]; leaves any URI with an explicit scheme untouched. */
private fun resolveHlsUri(uri: String, playlistUrl: String): String? = when {
    URI_SCHEME_REGEX.containsMatchIn(uri) -> uri
    else -> playlistUrl.toHttpUrlOrNull()?.resolve(uri)?.toString() ?: UrlUtils.fixUrl(uri, playlistUrl)
}

private const val PLAYLIST_SEPARATOR = "#EXT-X-STREAM-INF:"
private const val MEDIA_TAG = "#EXT-X-MEDIA:"
private const val IFRAME_STREAM_TAG = "#EXT-X-I-FRAME-STREAM-INF:"
private val MEDIA_TYPES = listOf("AUDIO", "SUBTITLES", "VIDEO", "CLOSED-CAPTIONS")
private val MASTER_ONLY_TAGS = listOf("#EXT-X-START:", "#EXT-X-SESSION-KEY:", "#EXT-X-SESSION-DATA:")
private val HLS_ATTRIBUTE_REGEX = Regex("""([A-Z0-9-]+)=(?:"([^"]*)"|([^,\r\n]*))""")
private val URI_SCHEME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
private val AUDIO_CODECS = setOf("mp4a", "opus", "vorbis", "ac-3", "ec-3", "flac", "alac")
