package eu.kanade.tachiyomi.animesource.model

import keiyoushi.annotation.AnimiruOnly
import java.nio.ByteBuffer

/**
 * A stream mpv reads through the source, see [eu.kanade.tachiyomi.animesource.online.AnimeHttpSource.createMPVStreamFactory].
 *
 * @since extensions-lib 18
 */
@AnimiruOnly
interface MPVStreamable {
    /** Fills [buffer] from its position: the bytes read, 0 at the end, negative on error. */
    fun read(buffer: ByteBuffer): Int

    /** The new position, or negative if the stream can't seek. */
    fun seek(position: Long): Long

    /** The size in bytes, or negative if unknown. */
    fun size(): Long

    /** Called from another thread to abort a blocking [read]. */
    fun cancel()

    fun close()
}
