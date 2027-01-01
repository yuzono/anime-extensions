package aniyomi.lib.mkvsync

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/** Runs [block] on the response. Unlike `await()`, a timeout also stops [block] while it reads a stalled body. */
internal suspend fun <T> OkHttpClient.read(url: HttpUrl, headers: Headers, range: String? = null, block: (Response) -> T): T {
    val request = Request.Builder().url(url).headers(headers).apply { range?.let { header("Range", it) } }.build()
    return suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) = continuation.resumeWith(runCatching { response.use(block) })
            },
        )
    }
}

private val contentRange = Regex("""bytes\s+(\d+)-(\d+)""")

/** First and last byte of a 206 response. */
internal fun Response.byteRange(): Pair<Long, Long>? = header("Content-Range")
    ?.let(contentRange::find)
    ?.let { it.groupValues[1].toLong() to it.groupValues[2].toLong() }
