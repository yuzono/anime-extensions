package aniyomi.lib.m3u8server

/**
 * Locates obfuscation junk inside downloaded segments so the proxy can strip
 * it before serving the segment to the player.
 */
object AutoDetector {

    // Magic headers for different formats
    private val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte())

    // Full GIF signatures: the bare "GIF" prefix is also a valid TS header
    // (sync byte, PUSI set, PID 0x946), so it cannot identify junk on its own.
    private val GIF87A_HEADER = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89A_HEADER = "GIF89a".toByteArray(Charsets.US_ASCII)
    private const val MPEG_TS_SYNC = 0x47.toByte()
    private val MP4_FTYP = byteArrayOf(0x66.toByte(), 0x74.toByte(), 0x79.toByte(), 0x70.toByte()) // "ftyp"
    private val AVI_RIFF = byteArrayOf(0x52.toByte(), 0x49.toByte(), 0x46.toByte(), 0x46.toByte()) // "RIFF"
    private val AVI_AVI = byteArrayOf(0x41.toByte(), 0x56.toByte(), 0x49.toByte(), 0x20.toByte()) // "AVI "
    private const val MPEG_TS_PACKET_SIZE = 188

    // An ftyp box holds a major brand, a minor version and a few compatible brands
    private const val MIN_FTYP_SIZE = 16
    private const val MAX_FTYP_SIZE = 256

    /**
     * Maximum distance to search for a (re)starting MPEG-TS packet grid, both
     * at the head of a segment and after an off-grid gap. Junk blocks are a
     * few hundred bytes; bounding the search keeps a random sync-looking byte
     * pattern deep inside non-TS data from being mistaken for a TS stream.
     */
    private const val SYNC_SEARCH_LIMIT = 8 * 1024

    /**
     * Returns the sorted, non-overlapping byte ranges (inclusive `[start, end]`)
     * of junk that must be stripped from a segment before it is served.
     *
     * MPEG-TS is a strict grid of 188-byte packets, so junk injected by an
     * obfuscator (a fake image header at the start, or further disguise blocks
     * between packets) always shows up as a gap in that grid. The detector
     * walks the grid and strips only the bytes between a packet and the next
     * verified packet grid, so packet payload is never inspected or altered;
     * magic bytes such as `FF D8 FF` occur by chance inside compressed audio
     * and video, and matching on them corrupts valid streams.
     *
     * MP4 and AVI segments can only carry a leading disguise block, which ends
     * where the container header found by [findContainerStart] begins.
     */
    fun detectInterleavedSkips(data: ByteArray): List<IntRange> {
        if (data.isEmpty()) return emptyList()

        val tsStart = findSyncGrid(data, 0)
        val disguised = hasImageMagicAt(data, 0)
        if (disguised) {
            // A container header ahead of the first grid wins: a TS-like grid
            // can then only be a chance match inside the container.
            val containerStart = findContainerStart(data, if (tsStart < 0) data.size else tsStart)
            if (containerStart > 0) return listOf(0 until containerStart)
        }
        if (tsStart < 0) {
            // A segment of one or two packets is too short for a grid
            val tailStart = if (disguised) findTailPackets(data, 1) else -1
            return if (tailStart > 0) listOf(0 until tailStart) else emptyList()
        }

        val regions = mutableListOf<IntRange>()
        if (tsStart > 0 && disguised) regions.add(0 until tsStart)

        var pos = tsStart
        while (pos < data.size) {
            // Any sync byte on the grid is a packet, including ones flagged
            // with transport_error_indicator. Only a junk block can put image
            // magic on a packet boundary, so that marks the start of a gap.
            if (data[pos] == MPEG_TS_SYNC && !hasImageMagicAt(data, pos)) {
                pos += MPEG_TS_PACKET_SIZE
                continue
            }
            val resume = findSyncGrid(data, pos + 1).takeIf { it >= 0 } ?: findTailPackets(data, pos + 1)
            // No grid resumes: a truncated final packet or trailing bytes we
            // cannot prove are junk, so leave them untouched.
            if (resume < 0) break
            regions.add(pos until resume)
            pos = resume
        }

        return regions
    }

    /**
     * Returns the first offset at or after [from], within [SYNC_SEARCH_LIMIT],
     * where a packet grid starts (see [isSyncGridAt]), or -1 if none.
     */
    private fun findSyncGrid(data: ByteArray, from: Int): Int {
        val searchEnd = minOf(data.size, from + SYNC_SEARCH_LIMIT)
        for (i in from until searchEnd) {
            if (isSyncGridAt(data, i)) return i
        }
        return -1
    }

    /**
     * True if a packet grid starts at [offset]: a plausible packet header
     * (sync byte, transport_error_indicator clear, non-reserved
     * adaptation_field_control) followed by two more packet slots that both
     * start with a sync byte. All three slots must fit in the buffer, so a
     * stray `0x47` near the end of a short non-TS segment is never taken for
     * a grid.
     */
    private fun isSyncGridAt(data: ByteArray, offset: Int): Boolean {
        if (offset + 2 * MPEG_TS_PACKET_SIZE >= data.size) return false
        if (data[offset] != MPEG_TS_SYNC) return false
        if (data[offset + 1].toInt() and 0x80 != 0) return false
        if (data[offset + 3].toInt() and 0x30 == 0) return false
        return data[offset + MPEG_TS_PACKET_SIZE] == MPEG_TS_SYNC &&
            data[offset + 2 * MPEG_TS_PACKET_SIZE] == MPEG_TS_SYNC
    }

    /**
     * Fallback for a gap followed by only one or two packets, which is too
     * short for [findSyncGrid]: the first offset after [from], within
     * [SYNC_SEARCH_LIMIT], from which the rest of the buffer is exactly whole
     * packets that each start with a sync byte; -1 if none.
     */
    private fun findTailPackets(data: ByteArray, from: Int): Int {
        val searchEnd = minOf(data.size - MPEG_TS_PACKET_SIZE, from + SYNC_SEARCH_LIMIT)
        for (i in from..searchEnd) {
            if ((data.size - i) % MPEG_TS_PACKET_SIZE != 0) continue
            if (data[i + 1].toInt() and 0x80 != 0 || data[i + 3].toInt() and 0x30 == 0) continue
            if ((i until data.size step MPEG_TS_PACKET_SIZE).all { data[it] == MPEG_TS_SYNC }) return i
        }
        return -1
    }

    private fun hasImageMagicAt(data: ByteArray, offset: Int): Boolean = matchesAt(data, offset, JPEG_HEADER) ||
        matchesAt(data, offset, PNG_HEADER) ||
        matchesAt(data, offset, GIF87A_HEADER) ||
        matchesAt(data, offset, GIF89A_HEADER)

    /**
     * Returns the offset of an MP4 (`ftyp` box) or AVI (`RIFF`…`AVI `) header
     * that starts after offset 0 and before [limit], or 0 if there is none.
     * Both headers are checked beyond their four magic bytes, so the search
     * can cover a whole segment without matching by chance inside media data.
     */
    private fun findContainerStart(data: ByteArray, limit: Int): Int {
        val searchEnd = minOf(data.size, limit)
        for (i in 1 until searchEnd) {
            if (isFtypBoxAt(data, i)) return i
            if (matchesAt(data, i, AVI_RIFF) && matchesAt(data, i + 8, AVI_AVI)) return i
        }

        return 0
    }

    /**
     * True if an MP4 `ftyp` box starts at [offset]: a 32-bit box size of a
     * plausible length, then `ftyp`, then a printable four-character brand.
     */
    private fun isFtypBoxAt(data: ByteArray, offset: Int): Boolean {
        if (offset + 12 > data.size || !matchesAt(data, offset + 4, MP4_FTYP)) return false
        val size = (data[offset].toInt() and 0xFF shl 24) or
            (data[offset + 1].toInt() and 0xFF shl 16) or
            (data[offset + 2].toInt() and 0xFF shl 8) or
            (data[offset + 3].toInt() and 0xFF)
        if (size !in MIN_FTYP_SIZE..MAX_FTYP_SIZE || size % 4 != 0) return false
        return (offset + 8 until offset + 12).all { data[it].toInt() in 0x20..0x7E }
    }

    private fun matchesAt(data: ByteArray, offset: Int, pattern: ByteArray): Boolean {
        if (offset + pattern.size > data.size) return false
        for (i in pattern.indices) {
            if (data[offset + i] != pattern[i]) return false
        }
        return true
    }
}
