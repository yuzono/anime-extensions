package eu.kanade.tachiyomi.animeextension.en.anichan

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The site's player sends its server requests with an `X-Wk` key id and gets the list back encrypted
 * with AES-GCM, under a key derived (HMAC-SHA256) from a secret in its script and the `n` value the
 * site handed out with the watch session.
 */
class SiteKeys(val keyId: String, private val secret: ByteArray) {
    fun decrypt(sessionKey: String, iv: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        val aesKey = mac.doFinal(sessionKey.toByteArray())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, Base64.decode(iv, Base64.DEFAULT)))
        }
        return cipher.doFinal(Base64.decode(data, Base64.DEFAULT)).decodeToString()
    }

    companion object {
        // "anichan_ws_n",O="<key id>",k="<base64>",b="<base64>": the secret is k XOR b.
        private val SCRIPT_REGEX = Regex(""""anichan_ws_n",\w+="(\w+)",\w+="([\w+/=]+)",\w+="([\w+/=]+)"""")

        fun fromScript(script: String): SiteKeys? {
            val (keyId, a, b) = SCRIPT_REGEX.find(script)?.destructured ?: return null
            val left = Base64.decode(a, Base64.DEFAULT)
            val right = Base64.decode(b, Base64.DEFAULT)
            if (left.size != right.size) return null
            return SiteKeys(keyId, ByteArray(left.size) { (left[it].toInt() xor right[it].toInt()).toByte() })
        }
    }
}

class WebResponse(val status: Int, val body: String)

/** The watch session's `n` value and the responses to the requests sent with it. */
class WatchSession(val key: String, val responses: List<WebResponse>)

@Serializable
private class BridgeResult(
    val n: String = "",
    val responses: List<BridgeResponse> = emptyList(),
)

@Serializable
private class BridgeResponse(
    val status: Int,
    val body: String,
)

/**
 * Sends GET [urls] from the app's WebView with the watch session that the site's own page saved there
 * once the user passed its check: the server only accepts that session from the browser that obtained
 * it. Only a blank page is loaded on the site's origin, so none of the site's scripts run; it reads the
 * stored `n` value and sends the requests. Returns null when there is no session.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
suspend fun fetchWithWatchSession(
    baseUrl: String,
    referer: String,
    userAgent: String?,
    urls: List<String>,
    headers: Map<String, String>,
): WatchSession? {
    val script = """
        (async () => {
          const n = localStorage.getItem("anichan_ws_n") || "";
          const responses = !n ? [] : await Promise.all(${urls.toJsonString()}.map(url =>
            fetch(url, { cache: "no-store", referrer: ${referer.toJsonString()}, headers: ${headers.toJsonString()} })
              .then(async r => ({ status: r.status, body: await r.text() }))
              .catch(() => ({ status: 0, body: "" }))));
          $BRIDGE_NAME.done(JSON.stringify({ n, responses }));
        })();
    """.trimIndent()

    val result = withTimeoutOrNull(30_000) { runInWebView(baseUrl, userAgent, script) }
        ?: throw IOException("AniChan's server list timed out")
    if (result.n.isEmpty()) return null
    return WatchSession(result.n, result.responses.map { WebResponse(it.status, it.body) })
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
private suspend fun runInWebView(baseUrl: String, userAgent: String?, script: String): BridgeResult {
    val handler = Handler(Looper.getMainLooper())
    return suspendCancellableCoroutine { continuation ->
        handler.post {
            val webView = try {
                WebView(Injekt.get<Application>())
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(IOException("WebView is not available", e))
                return@post
            }
            var started = false
            var done = false
            fun finish(result: BridgeResult) {
                if (done) return
                done = true
                webView.destroy()
                if (continuation.isActive) continuation.resume(result)
            }
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            // The same user agent as the app's WebView, where the session was created.
            if (userAgent != null) webView.settings.userAgentString = userAgent
            webView.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun done(json: String) {
                        val result = runCatching { json.parseAs<BridgeResult>() }.getOrDefault(BridgeResult())
                        handler.post { finish(result) }
                    }
                },
                BRIDGE_NAME,
            )
            webView.webViewClient = object : WebViewClient() {
                // Stay on the blank page.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun onPageFinished(view: WebView, url: String?) {
                    if (started || done) return
                    started = true
                    view.evaluateJavascript(script, null)
                }
            }
            continuation.invokeOnCancellation { handler.post { finish(BridgeResult()) } }
            webView.loadDataWithBaseURL("$baseUrl/", "<html></html>", "text/html", null, null)
        }
    }
}

private const val BRIDGE_NAME = "AniChanBridge"
