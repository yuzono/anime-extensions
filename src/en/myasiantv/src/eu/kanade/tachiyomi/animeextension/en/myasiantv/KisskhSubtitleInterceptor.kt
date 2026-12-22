package eu.kanade.tachiyomi.animeextension.en.myasiantv

import keiyoushi.lib.cryptoaes.CryptoAES
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * The backup server's subtitles (`….srt.txt1` / `….srt.txt`) are SRT files whose text lines are
 * each AES-CBC encrypted and base64 encoded. Serve them decrypted so the player can show them.
 */
class KisskhSubtitleInterceptor : StreamInterceptor {

    override fun handles(url: HttpUrl): Boolean = ENCRYPTED_SUFFIXES.any { url.encodedPath.endsWith(it) }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder().removeHeader("Range").build()
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response

        val keys = if (request.url.encodedPath.endsWith(".txt1")) listOf(TXT1_KEY, TXT_KEY) else listOf(TXT_KEY, TXT1_KEY)
        val text = response.body.string()
            .lineSequence()
            .joinToString("\n") { line -> decryptLine(line, keys) }

        return response.newBuilder()
            .code(200)
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Range")
            .body(text.toResponseBody(SRT_TYPE))
            .build()
    }

    private fun decryptLine(line: String, keys: List<Pair<ByteArray, ByteArray>>): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || "-->" in trimmed || trimmed.all(Char::isDigit)) return line
        return keys.firstNotNullOfOrNull { (key, iv) -> CryptoAES.decrypt(trimmed, key, iv).ifEmpty { null } } ?: line
    }

    companion object {
        private val ENCRYPTED_SUFFIXES = listOf(".srt.txt1", ".srt.txt")
        private val TXT1_KEY = "AmSmZVcH93UQUezi".toByteArray() to "ReBKWW8cqdjPEnF6".toByteArray()
        private val TXT_KEY = "8056483646328763".toByteArray() to "6852612370185273".toByteArray()
        private val SRT_TYPE = "application/x-subrip; charset=utf-8".toMediaType()
    }
}
