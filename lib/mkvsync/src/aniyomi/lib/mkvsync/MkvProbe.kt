package aniyomi.lib.mkvsync

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.EOFException

internal class MkvTrack(val number: Int, private val type: Int, val language: String?, val name: String?, val codecDelayNs: Long) {
    val isVideo get() = type == 1
    val isAudio get() = type == 2
}

/** [startsMs] is the time of the first frame of each video and audio track. */
internal class MkvProbe(val timestampScale: Long, val tracks: List<MkvTrack>, val startsMs: Map<Int, Double>)

/** Reads the tracks of an MKV and where they start, with a few small Range requests. */
internal class MkvProber(private val client: OkHttpClient, private val url: HttpUrl, private val headers: Headers) {
    private var timestampScale = 1_000_000L
    private var tracks = emptyList<MkvTrack>()
    private var inSegment = false
    private var result: MkvProbe? = null

    suspend fun probe(): MkvProbe? {
        var offset: Long? = 0L
        var requests = 0
        while (offset != null && requests++ < MAX_REQUESTS) {
            val from: Long = offset
            offset = client.read(url, headers, "bytes=$from-${from + PROBE_BYTES - 1}") { readFrom(it, from) }
        }
        return result
    }

    /** Offset to go on from, or null when done: [result] is set if it worked. */
    private fun readFrom(response: Response, from: Long): Long? {
        val served = if (response.code == 206) response.byteRange()?.first else 0L.takeIf { response.code == 200 }
        if (served != from) return null
        val src = response.body.source()
        var position = from
        try {
            while (true) {
                val header = Ebml.readHeader(src) ?: return null
                position += header.length
                if (from == 0L && position == header.length.toLong() && header.id != Ebml.HEADER) return null
                if (!inSegment && header.id == Ebml.SEGMENT) {
                    inSegment = true
                    continue
                }
                if (header.id == Ebml.CLUSTER) {
                    if (tracks.isNotEmpty()) result = MkvProbe(timestampScale, tracks, readStarts(src, header))
                    return null
                }
                if (header.unknownSize) return null
                position += header.size
                when {
                    // Attached fonts can be many MB: request what follows instead of reading them
                    header.size > MAX_ELEMENT_BYTES -> return position.takeIf { header.id != Ebml.TRACKS }
                    header.id == Ebml.INFO -> parseInfo(src.readByteArray(header.size))
                    header.id == Ebml.TRACKS -> parseTracks(src.readByteArray(header.size))
                    else -> src.skip(header.size)
                }
            }
        } catch (_: EOFException) {
            return null
        }
    }

    private fun parseInfo(body: ByteArray) = Ebml.forEachChild(body) { header, src ->
        if (header.id == Ebml.TIMESTAMP_SCALE) timestampScale = Ebml.readUInt(src, header.size) else src.skip(header.size)
    }

    private fun parseTracks(body: ByteArray) = Ebml.forEachChild(body) { header, src ->
        val entry = src.readByteArray(header.size)
        if (header.id == Ebml.TRACK_ENTRY) tracks += parseTrack(entry)
    }

    private fun parseTrack(body: ByteArray): MkvTrack {
        val values = mutableMapOf<Long, ByteArray>()
        Ebml.forEachChild(body) { header, src -> values[header.id] = src.readByteArray(header.size) }
        fun int(id: Long) = values[id]?.let { Ebml.readUInt(Buffer().write(it), it.size.toLong()) } ?: 0L
        fun text(id: Long) = values[id]?.decodeToString()?.trimEnd('\u0000')
        return MkvTrack(
            number = int(Ebml.TRACK_NUMBER).toInt(),
            type = int(Ebml.TRACK_TYPE).toInt(),
            language = text(Ebml.LANGUAGE_BCP47) ?: text(Ebml.LANGUAGE),
            name = text(Ebml.TRACK_NAME),
            codecDelayNs = int(Ebml.CODEC_DELAY),
        )
    }

    /** Reads clusters from [first] on until every track started. */
    private fun readStarts(src: BufferedSource, first: Ebml.Header): Map<Int, Double> {
        val wanted = tracks.filter { it.isVideo || it.isAudio }.associateBy { it.number }
        val starts = mutableMapOf<Int, Double>()
        var videoBlocks = 0
        var clusterTime = 0L

        fun readBlock(size: Long) {
            val (number, length) = Ebml.readVint(src, mask = true) ?: throw EOFException()
            val ticks = clusterTime + src.readShort()
            src.skip(size - length - 2)
            val track = wanted[number.toInt()] ?: return
            // Players subtract the codec delay
            val timeMs = (ticks * timestampScale - track.codecDelayNs) / 1_000_000.0
            starts[track.number] = minOf(timeMs, starts[track.number] ?: timeMs)
            if (track.isVideo) videoBlocks++
        }

        var header: Ebml.Header? = first
        var scanned = 0L
        try {
            // Blocks are not in display order: a later video block can have an earlier time
            while (header != null && scanned < PROBE_BYTES && (videoBlocks < MIN_VIDEO_BLOCKS || starts.size < wanted.size)) {
                when (header.id) {
                    // Reads on into the children
                    Ebml.CLUSTER, Ebml.BLOCK_GROUP -> Unit
                    Ebml.CLUSTER_TIMESTAMP -> clusterTime = Ebml.readUInt(src, header.size)
                    Ebml.SIMPLE_BLOCK, Ebml.BLOCK -> readBlock(header.size)
                    in Ebml.segmentChildren -> return starts
                    else -> src.skip(header.size)
                }
                if (header.id != Ebml.CLUSTER && header.id != Ebml.BLOCK_GROUP) scanned += header.size
                header = Ebml.readHeader(src)
            }
        } catch (_: EOFException) {
            // Short file: what was read is all there is
        }
        return starts
    }

    private companion object {
        const val MAX_REQUESTS = 5
        const val PROBE_BYTES = 2L * 1024 * 1024
        const val MAX_ELEMENT_BYTES = 65_536L
        const val MIN_VIDEO_BLOCKS = 8
    }
}
