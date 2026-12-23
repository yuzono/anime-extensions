package eu.kanade.tachiyomi.animeextension.en.anisnatch

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Loads the site's player page the way the site does, in an iframe of a page on the site, so the
 * browser check it runs first passes, and returns the player page it reloads to.
 */
class PlayerResolver(private val userAgent: String?) {
    private val context: Application by injectLazy()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val mutex = Mutex()

    /** [token] and [animeId] are what the site's watch page offers its player. */
    suspend fun playerHtml(pageUrl: String, playerUrl: String, token: String, animeId: Int): String = mutex.withLock {
        // The other servers of the episode would only show the same CAPTCHA again
        if (SystemClock.elapsedRealtime() < captchaUntil) throw IOException(CAPTCHA_MESSAGE)
        val result = withTimeoutOrNull(TIMEOUT_MS) { load(pageUrl, wrapperHtml(playerUrl, token, animeId)) }
            ?: throw IOException("The player's browser check didn't finish in time")
        if (result.exceptionOrNull()?.message == CAPTCHA_MESSAGE) captchaUntil = SystemClock.elapsedRealtime() + CAPTCHA_PAUSE_MS
        result
    }.getOrThrow()

    private var captchaUntil = 0L

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun load(pageUrl: String, html: String): Result<String> = suspendCancellableCoroutine { cont ->
        val finished = AtomicBoolean(false)
        var webView: WebView? = null
        val siteHost = pageUrl.toHttpUrl().host

        fun finish(result: Result<String>) {
            if (!finished.compareAndSet(false, true)) return
            handler.post {
                webView?.destroy()
                webView = null
            }
            cont.resume(result)
        }

        val poll = object : Runnable {
            // When the check stays up, it has usually set its cookie but not reloaded: reload it once ourselves
            private var checkingSince = 0L
            private var reloaded = false

            override fun run() {
                val view = webView ?: return
                if (finished.get()) return
                view.evaluateJavascript(READ_PLAYER_SCRIPT) { raw ->
                    val value = runCatching { raw.parseAs<String>() }.getOrNull().orEmpty()
                    when {
                        value.startsWith("H:") -> finish(Result.success(value.substring(2)))
                        value.startsWith("E:") -> finish(Result.failure(IOException(value.substring(2).ifBlank { "The player's browser check failed" })))
                        else -> {
                            val now = SystemClock.elapsedRealtime()
                            if (!value.startsWith(CHECKING)) {
                                checkingSince = 0L
                            } else if (checkingSince == 0L) {
                                checkingSince = now
                            } else if (!reloaded && now - checkingSince > CHECK_STALL_MS) {
                                reloaded = true
                                view.evaluateJavascript(RELOAD_PLAYER_SCRIPT, null)
                            }
                            handler.postDelayed(this, POLL_MS)
                        }
                    }
                }
            }
        }

        handler.post {
            if (finished.get()) return@post
            try {
                webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.blockNetworkImage = true
                    settings.mediaPlaybackRequiresUserGesture = true
                    userAgent?.let { settings.userAgentString = it }
                    webViewClient = object : WebViewClient() {
                        // Keeps ad redirects from taking the page off the site
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame && request.url.host != siteHost
                    }
                    loadDataWithBaseURL(pageUrl, html, "text/html", "UTF-8", null)
                }
                handler.postDelayed(poll, POLL_MS)
            } catch (e: Exception) {
                // Thrown here it would crash the app, e.g. while the WebView provider updates
                finish(Result.failure(IOException("Could not start a WebView: ${e.message}", e)))
            }
        }

        cont.invokeOnCancellation {
            finished.set(true)
            handler.post {
                webView?.destroy()
                webView = null
            }
        }
    }

    private fun wrapperHtml(playerUrl: String, token: String, animeId: Int): String {
        val src = playerUrl.replace("&", "&amp;").replace("\"", "&quot;")
        val script = "var snatchToken = ${token.toJsonString()};" +
            "function getAnimeId() { return $animeId; }" +
            "function isMobile() { return true; }" +
            "function getFullscreenData() { return false; }" +
            "function videoCrashed() {}"
        return """<!doctype html><html><head><script>$script</script></head><body><iframe id="player" src="$src" width="640" height="360" allow="autoplay; fullscreen"></iframe></body></html>"""
    }

    companion object {
        private const val TIMEOUT_MS = 30_000L
        private const val POLL_MS = 400L
        private const val CHECK_STALL_MS = 8_000L
        private const val CAPTCHA_PAUSE_MS = 20_000L
        private const val CAPTCHA_MESSAGE = "Open the episode in WebView and finish the security check"
        private const val CHECKING = "W:check"

        private const val RELOAD_PLAYER_SCRIPT = "document.getElementById('player').contentWindow.location.reload()"

        // "W:" while the check runs; "E:" with the check's message when it fails; "H:" and the player page once it loaded
        private val READ_PLAYER_SCRIPT = """
            (function() {
                var frame = document.getElementById('player');
                if (!frame) return '';
                var doc;
                try { doc = frame.contentDocument; } catch (e) { return 'E:' + e.message; }
                if (!doc) return 'E:The player left the site';
                if (!doc.documentElement || doc.readyState === 'loading') return 'W:loading ' + doc.location.href;
                if (doc.location.href.indexOf('/video/') < 0) return 'W:at ' + doc.location.href;
                if (doc.querySelector('.captcha-overlay.active')) return 'E:$CAPTCHA_MESSAGE';
                var panel = doc.getElementById('panel');
                if (panel && panel.classList.contains('error')) {
                    var status = doc.getElementById('status');
                    return 'E:' + (status ? status.textContent : '');
                }
                if (panel) return 'W:check ' + (doc.getElementById('status') || {}).textContent;
                if (/404/.test(doc.title)) return 'E:The site has no player for this server';
                return 'H:' + doc.documentElement.outerHTML;
            })()
        """.trimIndent()
    }
}
