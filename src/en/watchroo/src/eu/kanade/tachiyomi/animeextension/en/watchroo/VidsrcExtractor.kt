package eu.kanade.tachiyomi.animeextension.en.watchroo

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import kotlin.time.Duration.Companion.seconds

/**
 * vidsrc.su gets its stream from an encrypted API that only its own WebAssembly decodes, so the player
 * is run in a WebView. Its player refuses to play inside an Android WebView, so the playlist is taken
 * from the decoded sources (or from the first HLS request, where the player does start). The CDN
 * answers only requests whose Origin and Referer are the player's origin.
 */
class VidsrcExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val segmentInterceptor: SegmentInterceptor,
) {
    private val context: Application by injectLazy()
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    suspend fun videosFromUrl(embedUrl: String): List<Video> {
        // The url comes from third-party page content: only fetch an HTTPS HLS playlist.
        val playlistUrl = capturePlaylist(embedUrl)
            ?.toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.encodedPath.endsWith(".m3u8") }
            ?.toString()
            ?: return emptyList()
        val origin = "https://${embedUrl.toHttpUrl().host}"
        val streamHeaders = headers.newBuilder()
            .set("Origin", origin)
            .set("Referer", "$origin/")
            .set("Accept", "*/*")
            .build()

        // A broken stream answers with an HTTP error and a JSON body, not a playlist.
        val (finalUrl, playlist) = client.get(playlistUrl, streamHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .use { it.request.url to if (it.isSuccessful) it.body.string() else "" }
        if (!playlist.startsWith("#EXTM3U")) return emptyList()
        // The variant and audio playlists may be on other hosts, whose segments need unwrapping too.
        segmentInterceptor.addHost(playlistUrl.toHttpUrl().host)
        segmentInterceptor.addHost(finalUrl.host)
        playlist.lineSequence()
            .flatMap { line ->
                if (line.startsWith("#")) URI_REGEX.findAll(line).map { it.groupValues[1] } else sequenceOf(line.trim())
            }
            .filter { it.isNotEmpty() }
            .mapNotNull { finalUrl.resolve(it)?.host }
            .forEach(segmentInterceptor::addHost)

        // Every title has a single resolution, listed once per audio codec: hand the player the master
        // playlist so it can switch audio languages.
        val height = RESOLUTION_REGEX.findAll(playlist).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
        return listOf(
            Video(
                videoUrl = playlistUrl,
                videoTitle = if (height != null) "Vidsrc - ${height}p" else "Vidsrc",
                headers = streamHeaders,
                resolution = height,
            ),
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun capturePlaylist(embedUrl: String): String? {
        val playlist = CompletableDeferred<String>()
        var webView: WebView? = null

        // Reads the playlist url from the decoded sources, which the page passes through JSON.parse.
        val poll = object : Runnable {
            override fun run() {
                val view = webView ?: return
                if (playlist.isCompleted) return
                view.evaluateJavascript(SOURCES_SCRIPT) { result ->
                    // Runs on the main thread, where a parse error would crash the app.
                    val url = runCatching { result?.parseAs<String?>() }.getOrNull()
                    if (!url.isNullOrEmpty()) playlist.complete(url)
                }
                handler.postDelayed(this, POLL_INTERVAL)
            }
        }

        handler.post {
            if (playlist.isCompleted) return@post
            // Thrown here, a setup error (e.g. no WebView installed) would crash the app.
            try {
                val view = WebView(context)
                webView = view
                with(view) {
                    // An off-screen WebView reports a 0x0 window until it is laid out, and the page then
                    // gets no stream url.
                    val metrics = context.resources.displayMetrics
                    measure(
                        View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, metrics.widthPixels, metrics.heightPixels)
                    with(settings) {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        userAgentString = headers["User-Agent"]
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            if (request.url.path.orEmpty().endsWith(".m3u8")) {
                                playlist.complete(request.url.toString())
                            }
                            return super.shouldInterceptRequest(view, request)
                        }
                    }
                    loadUrl(embedUrl, mapOf("Referer" to headers["Referer"].orEmpty()))
                }
            } catch (e: Exception) {
                webView?.destroy()
                webView = null
                playlist.completeExceptionally(e)
                return@post
            }
            handler.postDelayed(poll, POLL_INTERVAL)
        }

        return try {
            withTimeoutOrNull(TIMEOUT) { playlist.await() }
        } finally {
            // Also stops a WebView the main thread has not created yet.
            playlist.cancel()
            handler.post {
                handler.removeCallbacks(poll)
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
    }

    companion object {
        private val TIMEOUT = 30.seconds
        private const val POLL_INTERVAL = 500L

        private val SOURCES_SCRIPT = """
            (function () {
                if (!window.__wrHooked) {
                    window.__wrHooked = true;
                    var parse = JSON.parse;
                    JSON.parse = function () {
                        var value = parse.apply(this, arguments);
                        try {
                            var sources = value && value.sources;
                            if (Array.isArray(sources)) {
                                for (var i = 0; i < sources.length; i++) {
                                    var url = sources[i] && sources[i].url;
                                    if (url && /\.m3u8/.test(url)) { window.__wrUrl = url; break; }
                                }
                            }
                        } catch (e) {}
                        return value;
                    };
                }
                return window.__wrUrl || "";
            })();
        """.trimIndent()
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""")
        private val URI_REGEX = Regex("""URI="([^"]+)"""")
    }
}
