package eu.kanade.tachiyomi.animeextension.es.dramadunyam

import java.security.MessageDigest

/**
 * Proof of work the site asks for before handing out play links: the smallest nonce whose
 * `sha256("$seed:$nonce")` starts with at least [difficulty] zero bits.
 */
internal fun solvePlayTicket(seed: String, difficulty: Int): Long {
    val sha256 = MessageDigest.getInstance("SHA-256")
    var nonce = 0L
    while (sha256.digest("$seed:$nonce".toByteArray()).leadingZeroBits() < difficulty) nonce++
    return nonce
}

private fun ByteArray.leadingZeroBits(): Int {
    var bits = 0
    for (byte in this) {
        val value = byte.toInt() and 0xFF
        if (value != 0) return bits + Integer.numberOfLeadingZeros(value) - 24
        bits += 8
    }
    return bits
}
