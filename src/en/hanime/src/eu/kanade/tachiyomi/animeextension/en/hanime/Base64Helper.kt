package eu.kanade.tachiyomi.animeextension.en.hanime

/**
 * Decodes a Base64-encoded string into raw bytes.
 *
 * Uses `android.util.Base64` with DEFAULT flags (standard Base64 with
 * line-break tolerance), matching how the site's own JavaScript decodes
 * the WASM blob. The handshake cipher keeps its own encoder/decoder in
 * `HandshakeCipher` because it needs URL-safe normalization and
 * no-line-break output instead.
 *
 * @throws IllegalArgumentException if [input] is not valid Base64.
 */
fun decodeBase64(input: String): ByteArray = android.util.Base64.decode(input, android.util.Base64.DEFAULT)
