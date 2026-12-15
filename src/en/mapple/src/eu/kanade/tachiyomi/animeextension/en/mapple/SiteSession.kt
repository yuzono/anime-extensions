package eu.kanade.tachiyomi.animeextension.en.mapple

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

private val diagnosticSequence = java.util.concurrent.atomic.AtomicLong(0)

private fun writeMappleLog(priority: Int, message: String) {
    val sequence = diagnosticSequence.incrementAndGet()
    val thread = Thread.currentThread().name.take(32)
    Log.println(priority, "MappleDiag", "#$sequence [$thread] ${diagnosticError(message).take(2500)}")
}

internal fun mappleLog(message: String) {
    // Routine request/lifecycle diagnostics should not appear as errors in logcat.
    writeMappleLog(Log.DEBUG, message)
}

internal fun mappleLogError(context: String, error: Throwable) {
    val details = diagnosticError(error.stackTraceToString())
    val chunks = details.chunked(1800).ifEmpty { listOf("<empty stack trace>") }
    chunks.forEachIndexed { index, chunk ->
        writeMappleLog(
            Log.ERROR,
            "$context exception=${error::class.qualifiedName} stackPart=${index + 1}/${chunks.size} $chunk",
        )
    }
}

/** Redact query strings, fragments, and opaque path segments before writing URLs to logs. */
internal fun diagnosticUrl(rawUrl: String?): String {
    if (rawUrl.isNullOrBlank()) return "<none>"
    return runCatching {
        val url = rawUrl.toHttpUrl()
        val safePath = url.encodedPath.split('/').joinToString("/") { segment ->
            val opaquePathValue = segment.length >= 12 && !segment.all(Char::isDigit)
            if (opaquePathValue) "<redacted>" else segment
        }
        "${url.scheme}://${url.host}${safePath.take(140)}"
    }.getOrElse { "<invalid-url>" }
}

internal fun diagnosticError(message: String?): String = message.orEmpty()
    .replace(Regex("https?://[^\\s]+")) { diagnosticUrl(it.value) }
    .replace(
        Regex("(?im)((?:authorization|proxy-authorization|cookie|set-cookie|x-[a-z0-9-]*(?:token|key)|api[_-]?key)(?:\\s+value)?\\s*[:=]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*')"),
        "$1<redacted>",
    )
    .replace(
        Regex("(?im)((?:authorization|proxy-authorization|cookie|set-cookie|x-[a-z0-9-]*(?:token|key)|api[_-]?key)(?:\\s+value)?\\s*[:=]\\s*)(?:basic|bearer)\\s+[^\\r\\n,;]+"),
        "$1<redacted>",
    )
    .replace(
        Regex("(?im)((?:authorization|proxy-authorization|cookie|set-cookie|x-[a-z0-9-]*(?:token|key)|api[_-]?key)(?:\\s+value)?\\s*[:=]\\s*)[^\\r\\n,;]+"),
        "$1<redacted>",
    )
    .replace(Regex("(?i)(authorization|cookie|set-cookie|token|api[_-]?key|secret|signature|seed)=([^\\s,;&]+)"), "$1=<redacted>")
    .replace(Regex("(?i)([\\\"']?(?:authorization|cookie|set-cookie|token|api[_-]?key|secret|signature|seed)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\\"',}\\s]+"), "$1<redacted>")
    .replace(Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/-]+=*"), "$1<redacted>")

class PageSession(val token: String, val expiresAtMs: Long)

/**
 * Loads the real Mapple page in a WebView and lets the site's own scripts create the session,
 * including the Cloudflare Turnstile check if the site asks for one. The page keeps the session
 * token in `window.__REQUEST_TOKEN__`; this class only reads it. The page also leaves its (now
 * verified) site cookie in the shared cookie store, so later API calls from the app are accepted.
 */
class SiteSessionLoader(
    private val baseUrl: String,
    private val client: OkHttpClient,
) {

    private val handler = Handler(Looper.getMainLooper())

    suspend fun load(): PageSession {
        val webViewRef = AtomicReference<WebView?>()
        val failure = CompletableDeferred<Throwable>()
        val creationToken = Any()
        val finished = AtomicBoolean(false)
        val startedAt = System.nanoTime()
        mappleLog("session: start base=${diagnosticUrl(baseUrl)} timeout=${TIMEOUT_MS}ms")

        handler.postAtTime(
            {
                if (!finished.get()) {
                    try {
                        webViewRef.set(createWebView(failure))
                    } catch (e: Throwable) {
                        failure.complete(e)
                    }
                }
            },
            creationToken,
            SystemClock.uptimeMillis(),
        )

        mappleLog("session: webview-load-start url=${diagnosticUrl(baseUrl)} timeoutMs=$TIMEOUT_MS")
        try {
            val session = withTimeoutOrNull(TIMEOUT_MS) { poll(webViewRef, failure) }
                ?: run {
                    mappleLog("session: TIMEOUT elapsed=${(System.nanoTime() - startedAt) / 1_000_000}ms")
                    throw Exception(
                        "Timed out waiting for Mapple's site check after ${TIMEOUT_MS}ms. " +
                            "Open Mapple in WebView once, let the page finish loading, then try again.",
                    )
                }
            mappleLog("session: webview-load-success tokenPresent=${session.token.isNotBlank()} expiresAt=${session.expiresAtMs} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            syncWebViewCookies()
            return session
        } finally {
            finished.set(true)
            handler.removeCallbacksAndMessages(creationToken)
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                webViewRef.getAndSet(null)?.apply {
                    mappleLog("session: webview-cleanup-start url=${diagnosticUrl(url)}")
                    stopLoading()
                    destroy()
                    mappleLog("session: webview-cleanup-complete")
                } ?: mappleLog("session: webview-cleanup-skipped reason=not-created")
            }
        }
    }

    private fun syncWebViewCookies() {
        val url = baseUrl.toHttpUrl()
        try {
            CookieManager.getInstance().flush()
            val cookieHeader = CookieManager.getInstance().getCookie(url.toString()).orEmpty()
            val cookies = cookieHeader.split(';').mapNotNull { Cookie.parse(url, it.trim()) }
            check(cookies.isNotEmpty()) { "WebView returned no site cookies" }

            client.cookieJar.saveFromResponse(url, cookies)
            val storedCookies = client.cookieJar.loadForRequest(url)
            val transferred = cookies.any { cookie ->
                storedCookies.any { stored -> stored.name == cookie.name && stored.value == cookie.value }
            }
            check(transferred) { "WebView cookies were not transferred to the OkHttp cookie jar" }
            mappleLog("session: synced ${cookies.size} WebView cookies to OkHttp")
        } catch (error: Exception) {
            mappleLog("session: WebView cookie sync failed type=${error::class.simpleName}")
            throw IllegalStateException("Mapple session cookie synchronization failed", error)
        }
    }

    private suspend fun poll(ref: AtomicReference<WebView?>, failure: CompletableDeferred<Throwable>): PageSession {
        val startNs = System.nanoTime()
        var pollCount = 0
        while (true) {
            pollCount++
            if (failure.isCompleted) throw failure.await()
            val webView = ref.get()
            if (webView != null) {
                val parts = evaluate(webView)?.trim('"')?.split('|')
                if (parts != null && parts.size == 2 && parts[0].length > 20) {
                    val expiresAt = parts[1].toDoubleOrNull()?.toLong() ?: 0L
                    if (expiresAt > System.currentTimeMillis()) {
                        mappleLog("page session: token-ready polls=$pollCount tokenLength=${parts[0].length} expiresAt=$expiresAt elapsedMs=${(System.nanoTime() - startNs) / 1_000_000}")
                        return PageSession(parts[0], expiresAt)
                    }
                }
            }
            if (pollCount == 1 || pollCount % 20 == 0) {
                mappleLog("page session: waiting polls=$pollCount webViewReady=${webView != null} elapsedMs=${(System.nanoTime() - startNs) / 1_000_000}")
            }
            delay(POLL_MS)
        }
    }

    private suspend fun evaluate(webView: WebView): String? = suspendCancellableCoroutine { cont ->
        handler.post {
            try {
                webView.evaluateJavascript(READ_SESSION_JS) { cont.resume(it) }
            } catch (e: Throwable) {
                mappleLogError("session: evaluate-javascript-failed", e)
                cont.resume(null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(failure: CompletableDeferred<Throwable>): WebView {
        val webView = WebView(applicationContext)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
        // The Turnstile widget runs in a cross-origin iframe and may need its own cookies.
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        mappleLog("webview: userAgent=${webView.settings.userAgentString}")

        // An off-screen WebView reports a 0x0 window until it is laid out; widgets dislike that.
        val metrics = applicationContext.resources.displayMetrics
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, metrics.widthPixels, metrics.heightPixels)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                mappleLog("session: page-start url=${diagnosticUrl(url)} title=${view?.title?.take(100)}")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                mappleLog("session: page-finished url=${diagnosticUrl(url)} title=${view?.title?.take(100)} progress=${view?.progress}")
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?,
            ) {
                if (request?.isForMainFrame == true || (errorResponse?.statusCode?.let { it in 400..599 } == true)) {
                    mappleLog(
                        "session: HTTP ${errorResponse?.statusCode} main=${request?.isForMainFrame} " +
                            "url=${diagnosticUrl(request?.url?.toString())}",
                    )
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                mappleLog(
                    "session: web-error main=${request?.isForMainFrame} code=${error?.errorCode} " +
                        "description=${diagnosticError(error?.description?.toString())} " +
                        "url=${diagnosticUrl(request?.url?.toString())}",
                )
                if (request?.isForMainFrame == true) {
                    failure.complete(
                        Exception(
                            "Mapple page failed to load (WebView ${error?.errorCode}): " +
                                diagnosticError(error?.description?.toString()),
                        ),
                    )
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                mappleLog("session: renderer-gone crashed=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}")
                failure.complete(Exception("Mapple WebView process crashed"))
                return true
            }
        }

        webView.loadUrl("$baseUrl/")
        return webView
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val POLL_MS = 500L

        // Returns "token|expiresAtMillis", or "" until the page has its session.
        const val READ_SESSION_JS =
            "(function(){var t=window.__REQUEST_TOKEN__,e=window.__REQUEST_TOKEN_EXPIRES_AT__;" +
                "return (typeof t==='string'&&typeof e==='number')?(t+'|'+e):'';})()"
    }
}

/**
 * Rejects non-public destinations before a URL is handed to a WebView or media parser.
 * The media OkHttp client also checks the connected socket address, which closes the
 * DNS-rebinding gap for requests made through that client.
 */
internal fun isSafePublicHttpUrl(rawUrl: String): Boolean = runCatching {
    val uri = URI(rawUrl)
    val uriHost = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching false
    if (uri.scheme !in listOf("http", "https") ||
        uri.userInfo != null || uri.port > 65535
    ) {
        return@runCatching false
    }
    val host = uriHost.removePrefix("[").removeSuffix("]")
    val addresses = InetAddress.getAllByName(host)
    addresses.isNotEmpty() && addresses.all(::isPublicNetworkAddress)
}.getOrDefault(false)

internal fun isPublicNetworkAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress ||
        address.isLinkLocalAddress || address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return false
    }

    val bytes = address.address.map { it.toInt() and 0xFF }
    return if (address is Inet4Address) {
        val a = bytes[0]
        val b = bytes[1]
        val c = bytes[2]
        when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && b in 64..127 -> false // Shared address space (100.64/10)
            a == 169 && b == 254 -> false
            a == 172 && b in 16..31 -> false
            a == 192 && b == 0 -> false // IETF protocol assignments and documentation
            a == 192 && b == 88 && c == 99 -> false // Deprecated 6to4 relay anycast
            a == 192 && b == 168 -> false
            a == 198 && b in 18..19 -> false // Benchmarking
            a == 198 && b == 51 && c == 100 -> false // Documentation (TEST-NET-2)
            a == 203 && b == 0 && c == 113 -> false // Documentation (TEST-NET-3)
            a >= 224 -> false // Multicast and reserved
            else -> true
        }
    } else {
        // IPv6 global unicast is currently allocated from 2000::/3. Reject all other
        // ranges, plus transition, documentation, and IPv4-embedded special-purpose blocks.
        if (bytes.size != 16) return false
        val first = bytes[0]
        val second = bytes[1]
        val third = bytes[2]
        val fourth = bytes[3]
        if ((first and 0xE0) != 0x20) return false
        if (first == 0x20 && second == 0x01) {
            if (third == 0x00 && fourth == 0x00) return false // Teredo (2001::/32)
            if (third == 0x00 && fourth == 0x02) return false // Benchmarking (2001:2::/48)
            if (third == 0x0D && fourth == 0xB8) return false // Documentation (2001:db8::/32)
            if (third == 0x00 && ((fourth and 0xF0) == 0x10 || (fourth and 0xF0) == 0x20)) return false // ORCHID (2001:10::/28) and ORCHIDv2 (2001:20::/28)
        }
        if (first == 0x20 && second == 0x02) return false // 6to4 (2002::/16)
        val mappedV4 = bytes.take(10).all { it == 0 } &&
            bytes[10] == 0xFF && bytes[11] == 0xFF
        if (mappedV4) {
            val v4 = InetAddress.getByAddress(bytes.takeLast(4).map { it.toByte() }.toByteArray())
            return isPublicNetworkAddress(v4)
        }
        true
    }
}
