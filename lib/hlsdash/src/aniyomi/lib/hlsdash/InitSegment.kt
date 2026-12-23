package aniyomi.lib.hlsdash

import java.nio.ByteBuffer

/** An fMP4 initialization segment, which describes the tracks of every segment that follows it. */
internal class InitSegment(private val data: ByteArray) {

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    private class Track(val start: Int, val handler: String?)

    private val buffer = ByteBuffer.wrap(data)

    private val tracks = boxes(0, data.size).filter { it.type == "moov" }
        .flatMap { boxes(it.body, it.end) }
        .filter { it.type == "trak" }
        .map { Track(it.start, handlerOf(it)) }

    fun hasTrack(handler: String) = tracks.any { it.handler == handler }

    /**
     * Returns the segment with only the first [handler] track left, or unchanged if it has no such track.
     *
     * The other `trak` boxes are renamed to `free` (padding), so no size or offset changes. The media
     * segments need no change: FFmpeg skips the samples of a track that the `moov` doesn't declare, and
     * HLS requires each track fragment to be addressed on its own, relative to its `moof` (RFC 8216, 3.3).
     */
    fun withOnly(handler: String): ByteArray {
        val kept = tracks.firstOrNull { it.handler == handler } ?: return data
        return data.copyOf().also { copy ->
            tracks.filter { it !== kept }.forEach { FREE.copyInto(copy, it.start + 4) }
        }
    }

    private fun handlerOf(trak: Box): String? {
        val mdia = boxes(trak.body, trak.end).firstOrNull { it.type == "mdia" } ?: return null
        val hdlr = boxes(mdia.body, mdia.end).firstOrNull { it.type == "hdlr" } ?: return null
        // Version and flags (4 bytes) and a reserved field (4 bytes) come before the handler type.
        return if (hdlr.body + 12 <= hdlr.end) fourCc(hdlr.body + 8) else null
    }

    /** Lists the boxes between two offsets, up to the first malformed one. */
    private fun boxes(from: Int, to: Int): List<Box> = buildList {
        var start = from
        while (start + 8 <= to) {
            val shortSize = buffer.getInt(start).toLong() and 0xFFFFFFFFL
            // A size of 1 means that a 64-bit size follows the type, and 0 that the box is the last one.
            val header = if (shortSize == 1L) 16 else 8
            if (start + header > to) break
            val size = when (shortSize) {
                0L -> (to - start).toLong()
                1L -> buffer.getLong(start + 8)
                else -> shortSize
            }
            if (size < header || size > to - start) break
            val end = start + size.toInt()
            add(Box(fourCc(start + 4), start, start + header, end))
            start = end
        }
    }

    private fun fourCc(offset: Int) = String(data, offset, 4, Charsets.ISO_8859_1)

    companion object {
        const val VIDEO_HANDLER = "vide"
        const val AUDIO_HANDLER = "soun"

        private val FREE = "free".toByteArray()
    }
}
