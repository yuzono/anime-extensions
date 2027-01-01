package aniyomi.lib.mkvsync

import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource

/**
 * Adds [shifts] (in ticks, by track number) to the block timestamps of an MKV read from [rangeStart] on.
 * They are 16-bit numbers changed in place, so every size and offset stays valid and seeking still works.
 *
 * From the middle of a cluster nothing is shifted until the next one. [onCluster] gets the offset of each cluster.
 */
internal class MkvTimestampPatchingSource(
    private val upstream: BufferedSource,
    rangeStart: Long,
    private val shifts: Map<Int, Int>,
    private val onCluster: (Long) -> Unit = {},
) : ForwardingSource(upstream) {

    private val out = Buffer()
    private var position = rangeStart
    private var scanning = rangeStart != 0L && !Ebml.startsAtSegmentChild(upstream)

    /** Bytes to pass on as they are before the next element. */
    private var untouched = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        while (true) {
            val read = when {
                out.size > 0L -> out.read(sink, byteCount)
                untouched > 0L -> upstream.read(sink, minOf(byteCount, untouched)).also { if (it > 0L) untouched -= it }
                upstream.exhausted() -> -1L
                scanning -> scanForCluster(sink, byteCount)
                else -> readElement()
            }
            if (read > 0L) position += read
            if (read != 0L) return read
        }
    }

    /** Copies the next header, and the timestamp of a block, to [out]. */
    private fun readElement(): Long {
        val header = Ebml.readHeader(upstream, out)
        when {
            // Goes on with the children
            header?.id == Ebml.SEGMENT || header?.id == Ebml.BLOCK_GROUP -> Unit
            header?.id == Ebml.CLUSTER -> onCluster(position)
            // Not an element: go on from the next cluster
            header == null || header.unknownSize -> scanning = true
            header.id == Ebml.SIMPLE_BLOCK || header.id == Ebml.BLOCK -> patchBlock(header.size)
            else -> {
                // The checksum no longer matches: turn it into padding
                if (header.id == Ebml.CRC32) {
                    val size = out.apply { skip(1) }.readByteString()
                    out.writeByte(Ebml.VOID.toInt()).write(size)
                }
                untouched = header.size
            }
        }
        return 0L
    }

    private fun patchBlock(size: Long) {
        val (track, length) = Ebml.readVint(upstream, mask = true, rawOut = out) ?: (0L to 0)
        // A range that ends within a timestamp or header keeps its last bytes as they are
        if (length == 0 || length + 2L > size || !upstream.request(2)) {
            scanning = true
            return
        }
        val time = upstream.readShort() + (shifts[track.toInt()] ?: 0)
        out.writeShort(time.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
        untouched = size - length - 2L
    }

    /** Passes bytes on until the next cluster. */
    private fun scanForCluster(sink: Buffer, byteCount: Long): Long {
        val next = upstream.buffer.indexOf(0x1F)
        if (next == 0L && atCluster()) {
            scanning = false
            return 0L
        }
        val count = if (next == -1L) upstream.buffer.size else maxOf(next, 1L)
        return upstream.read(sink, minOf(byteCount, count))
    }

    /** Checks the first child too, as media data can contain the id of a cluster. */
    private fun atCluster(): Boolean {
        val peek = upstream.peek()
        return Ebml.readHeader(peek)?.id == Ebml.CLUSTER && Ebml.readVint(peek, mask = false)?.first in clusterChildren
    }

    private companion object {
        val clusterChildren = setOf(Ebml.CLUSTER_TIMESTAMP, Ebml.CRC32, 0xA7L, 0xABL, Ebml.SIMPLE_BLOCK, Ebml.BLOCK_GROUP, Ebml.VOID)
    }
}
