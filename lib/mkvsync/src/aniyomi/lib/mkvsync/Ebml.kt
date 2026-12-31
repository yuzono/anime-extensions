package aniyomi.lib.mkvsync

import okio.Buffer
import okio.BufferedSource

/** Matroska element ids and the EBML encoding they are read with. */
internal object Ebml {
    const val HEADER = 0x1A45DFA3L
    const val SEGMENT = 0x18538067L
    const val INFO = 0x1549A966L
    const val TIMESTAMP_SCALE = 0x2AD7B1L
    const val TRACKS = 0x1654AE6BL
    const val TRACK_ENTRY = 0xAEL
    const val TRACK_NUMBER = 0xD7L
    const val TRACK_TYPE = 0x83L
    const val TRACK_NAME = 0x536EL
    const val LANGUAGE = 0x22B59CL
    const val LANGUAGE_BCP47 = 0x22B59DL
    const val CODEC_DELAY = 0x56AAL
    const val CLUSTER = 0x1F43B675L
    const val CLUSTER_TIMESTAMP = 0xE7L
    const val BLOCK_GROUP = 0xA0L
    const val BLOCK = 0xA1L
    const val SIMPLE_BLOCK = 0xA3L
    const val CRC32 = 0xBFL
    const val VOID = 0xECL

    // Void is left out: its id is a single byte, which media data in the middle of a cluster often matches
    val segmentChildren = setOf(
        0x114D9B74L, // SeekHead
        INFO,
        TRACKS,
        0x1043A770L, // Chapters
        0x1941A469L, // Attachments
        0x1C53BB6BL, // Cues
        0x1254C367L, // Tags
        CLUSTER,
    )

    class Header(val id: Long, val size: Long, val unknownSize: Boolean, val length: Int)

    /** Length of the number starting with [firstByte], or -1 if none can. */
    fun vintLength(firstByte: Int): Int = if (firstByte == 0) -1 else Integer.numberOfLeadingZeros(firstByte) - 23

    /**
     * Reads a variable-length number and its length, copying its bytes to [rawOut].
     * Ids keep the length marker bit, sizes and track numbers don't ([mask]).
     */
    fun readVint(src: BufferedSource, mask: Boolean, rawOut: Buffer? = null): Pair<Long, Int>? {
        if (!src.request(1)) return null
        val first = src.buffer[0].toInt() and 0xFF
        val length = vintLength(first)
        if (length < 0 || !src.request(length.toLong())) return null
        var value = 0L
        repeat(length) { i ->
            var byte = src.readByte().toInt() and 0xFF
            rawOut?.writeByte(byte)
            if (i == 0 && mask) byte = byte and ((1 shl (8 - length)) - 1)
            value = (value shl 8) or byte.toLong()
        }
        return value to length
    }

    fun readHeader(src: BufferedSource, rawOut: Buffer? = null): Header? {
        val (id, idLength) = readVint(src, mask = false, rawOut) ?: return null
        val (size, sizeLength) = readVint(src, mask = true, rawOut) ?: return null
        return Header(id, size, size == (1L shl (7 * sizeLength)) - 1L, idLength + sizeLength)
    }

    fun readUInt(src: BufferedSource, length: Long): Long {
        var value = 0L
        for (i in 0 until length) value = (value shl 8) or (src.readByte().toLong() and 0xFF)
        return value
    }

    /** Calls [onChild] on each child in [body]; it has to read exactly the child's size. */
    inline fun forEachChild(body: ByteArray, onChild: (Header, Buffer) -> Unit) {
        val src = Buffer().write(body)
        while (!src.exhausted()) {
            val header = readHeader(src) ?: return
            if (header.unknownSize || header.size > src.size) return
            onChild(header, src)
        }
    }

    /** Whether [src] is at a child of the segment. Consumes nothing. */
    fun startsAtSegmentChild(src: BufferedSource): Boolean = readVint(src.peek(), mask = false)?.first in segmentChildren
}
