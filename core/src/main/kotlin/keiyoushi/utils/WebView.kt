package keiyoushi.utils

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import uy.kohesive.injekt.injectLazy
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal fun offscreenSize(): Point = Point(1000, 1000)
internal fun layOutOffscreen(webView: WebView) {}

class WebViewScope<T> internal constructor(
    internal val webView: WebView,
    private val deferred: CompletableDeferred<T>,
) {
    var userAgent: String
        get() = webView.settings.userAgentString
        set(value) {
            Handler(Looper.getMainLooper()).post {
                webView.settings.userAgentString = value
            }
        }

    fun resolve(value: T) {
        deferred.complete(value)
    }

    fun reject(error: Throwable) {
        deferred.completeExceptionally(error)
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun initSettings() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
    }

    fun webMessageBridge(name: String, allowedOriginRules: Set<String> = setOf("*"), handler: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            webView.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun postMessage(message: String) {
                        handler(message)
                    }
                },
                name,
            )
        }
    }

    fun loadData(baseUrl: String, html: String) {
        Handler(Looper.getMainLooper()).post {
            webView.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
        }
    }
}

suspend fun <T> runWebView(
    timeout: Duration = 2.minutes,
    block: suspend WebViewScope<T>.() -> Unit,
): T = withContext(Dispatchers.Main) {
    suspendCancellableCoroutine { continuation ->
        val context: Application by injectLazy()
        val deferred = CompletableDeferred<T>()
        val webView = WebView(context)
        val scope = WebViewScope(webView, deferred)
        scope.initSettings()

        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
            try {
                withTimeout(timeout) {
                    scope.block()
                    val result = deferred.await()
                    if (continuation.isActive) continuation.resume(result)
                }
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(e))
            } finally {
                webView.stopLoading()
                webView.destroy()
            }
        }

        continuation.invokeOnCancellation {
            job.cancel()
            webView.stopLoading()
            webView.destroy()
        }
    }
}
