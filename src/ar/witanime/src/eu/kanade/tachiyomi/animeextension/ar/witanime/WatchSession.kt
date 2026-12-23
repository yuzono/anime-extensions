package eu.kanade.tachiyomi.animeextension.ar.witanime

import android.annotation.SuppressLint
import android.app.Application
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.injectLazy
import java.io.IOException

/**
 * Talks to the watch API from the app's WebView, for when the site doesn't serve it to the app's HTTP
 * client. The WebView keeps its own User-Agent and headers, which name it as a WebView of this app, and
 * the site's page runs unchanged, its check for app WebViews included: if the site refuses, so do we.
 */
class WatchSession {
    private val context: Application by injectLazy()
    private val mutex = Mutex()

    /** Opens the watch page and returns the servers its player loaded. */
    suspend fun sources(watchUrl: String): SourcesDto = run(READ_SOURCES_SCRIPT, watchUrl.toHttpUrl().host) { loadUrl(watchUrl) }.parseAs()

    /** Unlocks a server's token and opens its gate, as the page does, and returns the hoster url it redirects to. */
    suspend fun hosterUrl(watchUrl: String, kind: String, token: String, csrfToken: String): String {
        val script = OPEN_SCRIPT
            .replace("__SOURCE__", "/watch/$kind-source/$token".toJsonString())
            .replace("__GATE__", "/watch/$kind-gate/$token".toJsonString())
            .replace("__CSRF__", csrfToken.toJsonString())
            .replace("__DOWNLOAD__", (kind == "download").toString())
        return run(script, watchUrl.toHttpUrl().host, untilLeaving = true) {
            loadDataWithBaseURL(watchUrl, BLANK_PAGE, "text/html", "UTF-8", null)
        }
    }

    // Some apps resolve every server of an episode at once, which is more than the site allows in a
    // minute. The servers past the limit fail right away, so the first ones, the preferred, still show.
    private val opened = ArrayDeque<Long>()

    @Volatile
    private var limitedUntil = 0L

    private fun takeSlot() {
        val now = SystemClock.elapsedRealtime()
        while (opened.isNotEmpty() && now - opened.first() > MINUTE_MS) opened.removeFirst()
        if (now < limitedUntil || opened.size >= SERVERS_PER_MINUTE) throw IOException(LIMIT_MESSAGE)
        opened.addLast(now)
    }

    private suspend fun run(script: String, siteHost: String, untilLeaving: Boolean = false, load: WebView.() -> Unit): String = mutex.withLock {
        if (untilLeaving) takeSlot()
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(TIMEOUT_MS) { poll(script, siteHost, untilLeaving, load) }
        } ?: throw IOException("WIT ANIME didn't answer in time")
    }

    /**
     * Runs [script] until it returns "R:<result>", "E:<message>" or "L:<seconds to wait>". With [untilLeaving],
     * the result is instead the url the page, or a frame in it, is redirected to when it leaves [siteHost].
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun poll(script: String, siteHost: String, untilLeaving: Boolean, load: WebView.() -> Unit): String {
        val result = CompletableDeferred<String>()
        fun fail(message: String) = result.completeExceptionally(IOException(message))

        val webView = try {
            WebView(context)
        } catch (e: Exception) {
            // E.g. while the WebView provider updates
            throw IOException("Could not start a WebView: ${e.message}", e)
        }
        try {
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.blockNetworkImage = true
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(webView, true)
            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame || request.url.host == siteHost) return false
                    // Otherwise it is an ad taking the page off the site
                    if (untilLeaving) result.complete(request.url.toString())
                    return true
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    val isGate = untilLeaving && request.url.host == siteHost && "-gate/" in request.url.path.orEmpty()
                    if (request.isForMainFrame || isGate) fail("WIT ANIME refused the request (${response.statusCode})")
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) fail("Could not load WIT ANIME: ${error.description}")
                }

                // Unhandled, it would take the app down with it
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail("The WebView stopped working")
                    return true
                }
            }
            if (untilLeaving) {
                onFrameLoad(webView) { url ->
                    if (url.toHttpUrlOrNull()?.host.let { it != null && it != siteHost }) result.complete(url)
                }
            }
            webView.load()

            while (!result.isCompleted) {
                delay(POLL_MS)
                if (result.isCompleted) break
                webView.evaluateJavascript(script) { raw ->
                    val value = runCatching { raw.parseAs<String>() }.getOrNull().orEmpty()
                    when {
                        value.startsWith("R:") -> result.complete(value.substring(2))
                        value.startsWith("E:") -> fail(value.substring(2))
                        value.startsWith("L:") -> {
                            limitedUntil = SystemClock.elapsedRealtime() + (value.substring(2).toLongOrNull() ?: 60L) * 1000
                            fail(LIMIT_MESSAGE)
                        }
                    }
                }
            }
            return result.await()
        } finally {
            webView.stopLoading()
            webView.destroy()
        }
    }

    /** Reports the address of every frame [webView] loads, which WebViewClient doesn't do for a redirected iframe. */
    @SuppressLint("RequiresFeature")
    private fun onFrameLoad(webView: WebView, onUrl: (String) -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            throw IOException("Update Android System WebView to play from WIT ANIME")
        }
        val anyOrigin = setOf("*")
        WebViewCompat.addWebMessageListener(webView, FRAME_LISTENER, anyOrigin) { _, message, _, _, _ ->
            message.data?.let(onUrl)
        }
        WebViewCompat.addDocumentStartJavaScript(webView, "$FRAME_LISTENER.postMessage(location.href)", anyOrigin)
    }

    companion object {
        private const val FRAME_LISTENER = "witAnimeFrame"

        private const val TIMEOUT_MS = 30_000L
        private const val POLL_MS = 300L
        private const val MINUTE_MS = 60_000L
        private const val SERVERS_PER_MINUTE = 5
        private const val LIMIT_MESSAGE = "WIT ANIME limits how many servers can be opened. Try again in a minute"

        // Reads the state of the page's own player once it has asked for its servers
        private val READ_SOURCES_SCRIPT = """
            (function() {
                var status = document.documentElement && document.documentElement.dataset.status;
                if (status) return 'E:WIT ANIME refused the episode page (' + status + ')';
                var player = document.querySelector('[x-data^="watchPlayer("]');
                if (!player || !window.Alpine || !player._x_dataStack) return '';
                var data = Alpine.${'$'}data(player);
                if (!data.sourcesLoaded) return '';
                if (data.sourcesError) return 'E:WIT ANIME refused the server list';
                return 'R:' + JSON.stringify({
                    players: data.players,
                    downloads: data.downloads,
                    csrfToken: document.querySelector('meta[name=csrf-token]').content
                });
            })()
        """.trimIndent()

        // The site opens the gate without a referrer
        private const val BLANK_PAGE = "<!doctype html><html><head><meta name=\"referrer\" content=\"no-referrer\"></head></html>"

        private val OPEN_SCRIPT = """
            (function() {
                // The script can run before the page has replaced about:blank, where the site's paths don't resolve
                if (!document.querySelector('meta[name=referrer]')) return '';
                if (window.witError !== undefined) return window.witError;
                window.witError = '';
                fetch(__SOURCE__, { method: 'POST', headers: { Accept: 'application/json', 'X-CSRF-TOKEN': __CSRF__ } })
                    .then(function(r) {
                        if (r.ok && __DOWNLOAD__) {
                            location.href = __GATE__;
                        } else if (r.ok) {
                            var frame = document.createElement('iframe');
                            frame.referrerPolicy = 'no-referrer';
                            frame.src = __GATE__;
                            document.body.appendChild(frame);
                        } else if (r.status === 429 && (r.headers.get('retry-after') || r.headers.get('x-ratelimit-remaining') === '0')) {
                            window.witError = 'L:' + (r.headers.get('retry-after') || '');
                        } else {
                            // The site also answers 429 for a server it refuses while others still open
                            window.witError = 'E:WIT ANIME refused the server (' + r.status + ')';
                        }
                    })
                    .catch(function(e) { window.witError = 'E:' + e.message; });
                return '';
            })()
        """.trimIndent()
    }
}
