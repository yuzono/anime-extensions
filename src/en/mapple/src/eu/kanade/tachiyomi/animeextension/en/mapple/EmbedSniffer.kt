package eu.kanade.tachiyomi.animeextension.en.mapple

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class SniffedEmbed(
    val streamUrls: List<String>,
    val subtitleUrls: List<String>,
    val validatedStreamUrl: String? = null,
)

/**
 * Opens a third-party embed player (the site's Servers 2-6) in a hidden WebView, nudges it to start
 * playing, and records HLS or DASH manifest candidates and subtitle files requested by the player.
 * Best effort: players that need a real interaction or add extra protection may need a dedicated
 * extractor instead.
 */
class EmbedSniffer(
    private val siteReferer: String,
    mediaClient: OkHttpClient,
) {

    // Proxy GET resources through OkHttp so each redirect hop receives DNS and socket checks.
    private val redirectSafeClient = mediaClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val handler = Handler(Looper.getMainLooper())

    // Each call owns its WebView and teardown token. Mapple already bounds concurrent hoster
    // resolution, so serializing here would unnecessarily make all eager embed loads sequential.
    suspend fun sniff(
        embedUrl: String,
        validateCandidate: suspend (String) -> Boolean,
    ): SniffedEmbed {
        val startedAt = SystemClock.elapsedRealtime()
        val diagnostics = EmbedDiagnostics()
        if (!withContext(Dispatchers.IO) { isSafePublicHttpUrl(embedUrl) }) {
            throw IllegalArgumentException("Embed URL is not a safe public HTTP(S) destination")
        }
        mappleLog("embed: start url=${diagnosticUrl(embedUrl)} timeout=${TIMEOUT_MS}ms thread=${Thread.currentThread().name}")
        val result = CompletableDeferred<SniffedEmbed>()
        val subtitles = CopyOnWriteArrayList<String>()
        val streams = CopyOnWriteArrayList<String>()
        val validating = ConcurrentHashMap.newKeySet<String>()
        val validationAttempts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val validationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val webViewRef = AtomicReference<WebView?>()
        val token = Any()

        handler.postAtTime(
            {
                try {
                    webViewRef.set(createWebView(embedUrl, result, streams, subtitles, validating, validationAttempts, validationScope, validateCandidate, token, diagnostics))
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            },
            token,
            SystemClock.uptimeMillis(),
        )

        try {
            return withTimeoutOrNull(TIMEOUT_MS) { result.await() }
                ?.also { mappleLog("embed: result-ready elapsed=${SystemClock.elapsedRealtime() - startedAt}ms streams=${it.streamUrls.size} subtitles=${it.subtitleUrls.size} streamUrls=${it.streamUrls.map(::diagnosticUrl)}") }
                ?: run {
                    mappleLog(
                        "embed: TIMEOUT elapsed=${SystemClock.elapsedRealtime() - startedAt}ms " +
                            "page=${diagnosticUrl(diagnostics.lastMainFrame.get())} " +
                            "requests=${diagnostics.requestCount.get()} loaded=${diagnostics.loadedResourceCount.get()} " +
                            "manifests=${diagnostics.manifestCount.get()} subtitles=${subtitles.size} " +
                            "blocked=${diagnostics.blockedNavigation.get()} webErrors=${diagnostics.webErrorCount.get()} " +
                            "sslErrors=${diagnostics.sslErrorCount.get()} lastError=${diagnostics.lastError.get()}",
                    )
                    throw Exception(
                        "No video stream found after ${TIMEOUT_MS}ms. " +
                            "Page=${diagnosticUrl(diagnostics.lastMainFrame.get())}; " +
                            "requests=${diagnostics.requestCount.get()}; " +
                            "blocked redirects=${diagnostics.blockedNavigation.get()}; " +
                            "last error=${diagnostics.lastError.get()}",
                    )
                }
        } finally {
            validationScope.cancel()
            handler.removeCallbacksAndMessages(token)
            // Finish teardown on the UI thread before releasing the resolver slot, otherwise
            // the next server can start while the previous hidden WebView is still alive.
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                webViewRef.getAndSet(null)?.apply {
                    val cleanupUrl = url
                    mappleLog("embed: webview-cleanup begin url=${diagnosticUrl(cleanupUrl)}")
                    stopLoading()
                    destroy()
                    mappleLog("embed: webview-cleanup complete url=${diagnosticUrl(cleanupUrl)}")
                } ?: mappleLog("embed: webview-cleanup skipped reason=webview-not-created")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        embedUrl: String,
        result: CompletableDeferred<SniffedEmbed>,
        streams: CopyOnWriteArrayList<String>,
        subtitles: CopyOnWriteArrayList<String>,
        validating: MutableSet<String>,
        validationAttempts: ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>,
        validationScope: CoroutineScope,
        validateCandidate: suspend (String) -> Boolean,
        token: Any,
        diagnostics: EmbedDiagnostics,
    ): WebView {
        val webView = WebView(applicationContext)
        val embedHost = embedUrl.toHttpUrl().host
        val validatedMainFrameHosts = ConcurrentHashMap.newKeySet<String>().apply { add(embedHost) }
        val validatingMainFrameHosts = ConcurrentHashMap.newKeySet<String>()
        val mainFrameNavigationGeneration = AtomicLong(0)
        val tapsScheduled = AtomicBoolean(false)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val metrics = applicationContext.resources.displayMetrics
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        mappleLog("embed: webview-created host=$embedHost js=true domStorage=true thirdPartyCookies=true viewport=${metricsSafeSize(webView)} density=${metrics.density}")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                val lower = url.lowercase()
                diagnostics.requestCount.incrementAndGet()
                if (request.url.scheme in listOf("http", "https") && !isSafePublicHttpUrl(url)) {
                    diagnostics.blockedNavigation.incrementAndGet()
                    diagnostics.lastError.set("blocked non-public resource destination")
                    mappleLog("embed: resource BLOCKED reason=non-public-destination url=${diagnosticUrl(url)}")
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Blocked",
                        emptyMap(),
                        java.io.ByteArrayInputStream(ByteArray(0)),
                    )
                }
                when {
                    SUBTITLE_EXTENSIONS.any { lower.contains(it) } && SUBTITLE_SKIP.none { lower.contains(it) } -> {
                        if (subtitles.size < MAX_SUBTITLES && url !in subtitles) {
                            subtitles.add(url)
                            mappleLog("embed: subtitle-candidate count=${subtitles.size} url=${diagnosticUrl(url)}")
                        } else {
                            mappleLog("embed: subtitle-ignored reason=${if (url in subtitles) "duplicate" else "limit"} url=${diagnosticUrl(url)}")
                        }
                    }
                    isStreamUrl(lower) && (addStreamCandidate(streams, url) || url in streams) -> {
                        diagnostics.manifestCount.incrementAndGet()
                        mappleLog("embed: manifest-candidate index=${streams.size} type=${if (lower.contains(".mpd")) "DASH" else "HLS-or-extensionless"} url=${diagnosticUrl(url)}")
                        // Retry a candidate once after a transient probe failure. Keep it in the
                        // stream list for ordering/deduplication, but don't permanently blacklist it.
                        if (validating.add(url)) {
                            val attempt = validationAttempts.computeIfAbsent(url) {
                                java.util.concurrent.atomic.AtomicInteger(0)
                            }.incrementAndGet()
                            if (attempt <= MAX_VALIDATION_ATTEMPTS) {
                                validationScope.launch {
                                    try {
                                        if (validateCandidate(url)) {
                                            mappleLog("embed: candidate-validated attempt=$attempt url=${diagnosticUrl(url)}")
                                            result.complete(SniffedEmbed(streams.toList(), subtitles.toList(), validatedStreamUrl = url))
                                        } else {
                                            mappleLog("embed: candidate-rejected attempt=$attempt url=${diagnosticUrl(url)}")
                                        }
                                    } catch (e: Exception) {
                                        mappleLog("embed: candidate-validation-failed attempt=$attempt type=${e::class.simpleName} message=${diagnosticError(e.message)} url=${diagnosticUrl(url)}")
                                    } finally {
                                        validating.remove(url)
                                    }
                                }
                            } else {
                                validating.remove(url)
                                mappleLog("embed: candidate-retry-limit url=${diagnosticUrl(url)}")
                            }
                        }
                    }
                }
                // Keep candidate detection above this point, then proxy GET resources so every
                // redirect destination is checked before WebView can follow it.
                if (request.method.equals("GET", ignoreCase = true) &&
                    request.url.scheme in listOf("http", "https")
                ) {
                    return interceptRedirectSafeGet(request)
                }
                return null
            }

            override fun onLoadResource(view: WebView?, url: String?) {
                diagnostics.loadedResourceCount.incrementAndGet()
            }

            // Ad redirects away from the player are not wanted.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val targetHost = request.url.host.orEmpty().lowercase()
                val targetUrl = request.url.toString()
                val allowedHost = sameSite(targetHost, embedHost) || isTrustedHostAlias(embedHost, targetHost)
                val validScheme = request.url.scheme in listOf("http", "https")
                val allowed = validScheme && allowedHost && targetHost in validatedMainFrameHosts
                if (allowed) {
                    mainFrameNavigationGeneration.incrementAndGet()
                    diagnostics.lastMainFrame.set(targetUrl)
                    mappleLog("embed: main-frame navigation allowed source=$embedHost target=$targetHost url=${diagnosticUrl(targetUrl)}")
                } else if (validScheme && allowedHost) {
                    // DNS resolution must not run inside this UI-thread callback. Cancel this
                    // navigation, resolve on IO, then retry it once the host has been validated.
                    diagnostics.blockedNavigation.incrementAndGet()
                    if (validatingMainFrameHosts.add(targetHost)) {
                        val deferredGeneration = mainFrameNavigationGeneration.get()
                        validationScope.launch {
                            val safe = isSafePublicHttpUrl(targetUrl)
                            validatingMainFrameHosts.remove(targetHost)
                            if (safe) {
                                validatedMainFrameHosts.add(targetHost)
                                withContext(Dispatchers.Main.immediate) {
                                    if (mainFrameNavigationGeneration.get() == deferredGeneration) {
                                        webView.loadUrl(targetUrl)
                                    } else {
                                        mappleLog("embed: deferred-navigation-skipped reason=newer-navigation-accepted target=$targetHost")
                                    }
                                }
                            } else {
                                diagnostics.lastError.set("blocked non-public main-frame destination")
                                mappleLog("embed: main-frame DNS validation BLOCKED target=$targetHost url=${diagnosticUrl(targetUrl)}")
                            }
                        }
                    }
                    mappleLog("embed: main-frame navigation deferred for DNS validation target=$targetHost url=${diagnosticUrl(targetUrl)}")
                } else {
                    diagnostics.blockedNavigation.incrementAndGet()
                    diagnostics.lastError.set("blocked main-frame navigation to $targetHost")
                    mappleLog("embed: main-frame navigation BLOCKED source=$embedHost target=$targetHost url=${diagnosticUrl(targetUrl)}")
                }
                return !allowed
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                val status = errorResponse?.statusCode
                if (request?.isForMainFrame == true || (status != null && status in 400..599)) {
                    val message = "HTTP $status at ${diagnosticUrl(request?.url?.toString())}"
                    diagnostics.lastError.set(message)
                    mappleLog("embed: HTTP-error status=$status reason=${errorResponse?.reasonPhrase} main=${request?.isForMainFrame} mime=${errorResponse?.mimeType} encoding=${errorResponse?.encoding} url=${diagnosticUrl(request?.url?.toString())}")
                    // A failed main document (notably Vidsrc's observed HTTP 522) cannot produce
                    // player requests. Fail immediately instead of occupying a preload slot for 35s.
                    if (request?.isForMainFrame == true && status != null && status >= 400) {
                        result.completeExceptionally(Exception(message))
                    }
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                diagnostics.lastMainFrame.set(url)
                mappleLog("embed: page-start url=${diagnosticUrl(url)} elapsed=${SystemClock.elapsedRealtime() - diagnostics.startedAt}ms")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                diagnostics.lastMainFrame.set(url)
                mappleLog("embed: page-finished url=${diagnosticUrl(url)} elapsed=${SystemClock.elapsedRealtime() - diagnostics.startedAt}ms requests=${diagnostics.requestCount.get()} loaded=${diagnostics.loadedResourceCount.get()} manifests=${diagnostics.manifestCount.get()} subtitles=${subtitles.size} blocked=${diagnostics.blockedNavigation.get()}")
                if (tapsScheduled.compareAndSet(false, true)) {
                    mappleLog("embed: schedule-play-nudges count=${NUDGE_DELAYS_MS.size} delays=${NUDGE_DELAYS_MS}")
                    scheduleNudges(view, token)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                diagnostics.webErrorCount.incrementAndGet()
                diagnostics.lastError.set("WebView ${error?.errorCode}: ${error?.description}")
                mappleLog(
                    "embed: web-error main=${request?.isForMainFrame} code=${error?.errorCode} " +
                        "description=${diagnosticError(error?.description?.toString())} " +
                        "url=${diagnosticUrl(request?.url?.toString())}",
                )
                if (request?.isForMainFrame == true) {
                    result.completeExceptionally(
                        Exception(
                            "Embed page failed to load (WebView ${error?.errorCode}): " +
                                diagnosticError(error?.description?.toString()),
                        ),
                    )
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                diagnostics.lastError.set("TLS error ${error?.primaryError} at ${diagnosticUrl(error?.url)}")
                diagnostics.sslErrorCount.incrementAndGet()
                mappleLog("embed: TLS-error count=${diagnostics.sslErrorCount.get()} primary=${error?.primaryError} url=${diagnosticUrl(error?.url)}")
                handler?.cancel()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                diagnostics.lastError.set("WebView renderer crashed")
                mappleLog("embed: renderer-gone crashed=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}")
                result.completeExceptionally(Exception("Embed WebView process crashed"))
                return true
            }
        }

        diagnostics.lastMainFrame.set(embedUrl)
        webView.loadUrl(embedUrl, mapOf("Referer" to siteReferer))
        return webView
    }

    /**
     * Fetch a WebView GET with redirects disabled, validating every Location before following it.
     * The media client's DNS and connected-socket guards are applied to every hop.
     * POST is not replayed because WebResourceRequest does not expose its body; Android also
     * omits POST requests from shouldInterceptRequest.
     */
    private fun interceptRedirectSafeGet(request: WebResourceRequest): WebResourceResponse {
        val cookieManager = CookieManager.getInstance()
        var currentUrl = request.url.toString()
        val originalUrl = request.url
        val originalHttpUrl = originalUrl.toString().toHttpUrl()
        val originalHost = originalHttpUrl.host
        val forwardedHeaders = request.requestHeaders.filterKeys { name ->
            name.lowercase() !in setOf("host", "connection", "content-length", "accept-encoding", "cookie", "proxy-authorization", "proxy-connection", "upgrade", "if-none-match", "if-modified-since")
        }
        var redirectCount = 0
        while (true) {
            if (!isSafePublicHttpUrl(currentUrl)) {
                mappleLog("embed: GET proxy BLOCKED unsafe destination url=${diagnosticUrl(currentUrl)}")
                return blockedResourceResponse()
            }
            if (request.isForMainFrame) {
                val destinationHost = currentUrl.toHttpUrl().host
                if (!sameSite(destinationHost, originalHost) &&
                    !isTrustedHostAlias(originalHost, destinationHost)
                ) {
                    mappleLog("embed: GET proxy BLOCKED main-frame redirect source=$originalHost target=$destinationHost")
                    return blockedResourceResponse()
                }
            }
            val builder = Request.Builder().url(currentUrl).get()
            forwardedHeaders.forEach { (name, value) ->
                // Authorization is scoped to the original origin, not merely its hostname.
                // A scheme or port change is a different origin even when the host is unchanged.
                val destination = currentUrl.toHttpUrl()
                val lowerName = name.lowercase()
                val credentialHeader = lowerName in setOf(
                    "authorization",
                    "proxy-authorization",
                    "x-api-key",
                    "api-key",
                    "x-auth-token",
                    "x-access-token",
                    "x-request-token",
                    "x-csrf-token",
                    "x-xsrf-token",
                )
                if (credentialHeader &&
                    (
                        destination.scheme != originalHttpUrl.scheme ||
                            !destination.host.equals(originalHost, ignoreCase = true) ||
                            destination.port != originalHttpUrl.port
                        )
                ) {
                    return@forEach
                }
                runCatching { builder.header(name, value) }
            }
            cookieManager.getCookie(currentUrl)?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
            val response = try {
                redirectSafeClient.newCall(builder.build()).execute()
            } catch (e: Exception) {
                mappleLog("embed: GET proxy failed type=${e::class.simpleName} message=${diagnosticError(e.message)} url=${diagnosticUrl(currentUrl)}")
                return WebResourceResponse("text/plain", "UTF-8", 502, "Upstream request failed", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
            }
            // Persist cookies on redirect responses before closing them, then let the next hop
            // obtain only cookies that CookieManager considers valid for its destination.
            response.headers.values("Set-Cookie").forEach { cookie ->
                cookieManager.setCookie(currentUrl, cookie)
            }
            cookieManager.flush()

            val location = response.header("Location")
            if (response.code in setOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()) {
                val nextUrl = response.request.url.resolve(location)?.toString()
                response.close()
                if (nextUrl == null || redirectCount >= MAX_SAFE_REDIRECTS ||
                    (originalUrl.scheme == "https" && nextUrl.startsWith("http://", ignoreCase = true))
                ) {
                    mappleLog("embed: GET proxy BLOCKED redirect-limit-or-downgrade from=${diagnosticUrl(currentUrl)} to=${diagnosticUrl(nextUrl)}")
                    return blockedResourceResponse()
                }
                currentUrl = nextUrl
                redirectCount++
                continue
            }
            if (response.code in 300..399) {
                response.close()
                mappleLog("embed: GET proxy rejected unsupported 3xx status=${response.code} url=${diagnosticUrl(currentUrl)}")
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    502,
                    "Unsupported upstream redirect",
                    emptyMap(),
                    java.io.ByteArrayInputStream(ByteArray(0)),
                )
            }
            val responseHeaders = linkedMapOf<String, String>()
            response.headers.names().forEach { name ->
                if (name.lowercase() !in setOf("set-cookie", "connection", "keep-alive", "transfer-encoding", "upgrade", "proxy-authenticate", "proxy-authorization")) {
                    responseHeaders[name] = response.headers.values(name).joinToString(", ")
                }
            }
            val contentType = response.body?.contentType()
            val mimeType = contentType?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream"
            val encoding = contentType?.charset()?.name() ?: if (mimeType.startsWith("text/") || mimeType.contains("json") || mimeType.contains("javascript")) "UTF-8" else null
            var body: java.io.InputStream = response.body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
            if (request.isForMainFrame && (
                    mimeType.equals("text/html", ignoreCase = true) ||
                        mimeType.equals("application/xhtml+xml", ignoreCase = true)
                    )
            ) {
                body = withDocumentBase(body, currentUrl)
                responseHeaders.remove("Content-Length")
                responseHeaders.remove("Content-Encoding")
            }
            return WebResourceResponse(mimeType, encoding, response.code, response.message.ifBlank { "OK" }, responseHeaders, body)
        }
    }

    /**
     * WebResourceResponse cannot expose the final URL after the proxy follows redirects.
     * Inject a base element into the final HTML so relative scripts, styles, and manifests
     * resolve against the validated redirect destination rather than the original embed URL.
     * Only a bounded prefix is buffered; the rest of the document remains streamed.
     */
    private fun withDocumentBase(input: java.io.InputStream, finalUrl: String): java.io.InputStream {
        val prefixLimit = 64 * 1024
        val prefixBuffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        while (prefixBuffer.size() < prefixLimit) {
            val count = input.read(chunk, 0, minOf(chunk.size, prefixLimit - prefixBuffer.size()))
            if (count <= 0) break
            prefixBuffer.write(chunk, 0, count)
            val current = prefixBuffer.toString(Charsets.ISO_8859_1.name())
            if (Regex("(?i)</head\\s*>|<head(?:\\s[^>]*)?>").containsMatchIn(current)) break
        }
        val prefix = prefixBuffer.toByteArray()
        val prefixText = String(prefix, Charsets.ISO_8859_1)
        val headMatch = Regex("(?i)<head(?:\\s[^>]*)?>").find(prefixText)
        val doctypeMatch = Regex("(?i)<!doctype[^>]*>").find(prefixText)
        val escapedUrl = finalUrl.replace("&", "&amp;").replace("'", "&#39;").replace("<", "&lt;")
        val baseTag = "<base href='$escapedUrl'>".toByteArray(Charsets.UTF_8)
        // If the document omits an explicit <head>, keep an existing doctype first so
        // injecting the base element does not accidentally switch the page into quirks mode.
        val insertion = headMatch?.range?.last?.plus(1) ?: doctypeMatch?.range?.last?.plus(1) ?: 0
        val parts = listOf(
            java.io.ByteArrayInputStream(prefix.copyOfRange(0, insertion)),
            java.io.ByteArrayInputStream(baseTag),
            java.io.ByteArrayInputStream(prefix.copyOfRange(insertion, prefix.size)),
            input,
        )
        return java.io.SequenceInputStream(java.util.Collections.enumeration(parts))
    }

    private fun blockedResourceResponse() = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Blocked",
        emptyMap(),
        java.io.ByteArrayInputStream(ByteArray(0)),
    )
    private fun scheduleNudges(webView: WebView, token: Any) {
        NUDGE_DELAYS_MS.forEach { delay ->
            handler.postAtTime(
                {
                    webView.evaluateJavascript(PLAY_JS, null)
                    tapCenter(webView)
                },
                token,
                SystemClock.uptimeMillis() + delay,
            )
        }
    }

    private fun tapCenter(webView: WebView) {
        val x = webView.width / 2f
        val y = webView.height / 2f
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, x, y, 0)
        webView.dispatchTouchEvent(down)
        webView.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun addStreamCandidate(streams: CopyOnWriteArrayList<String>, url: String): Boolean = synchronized(streams) {
        if (streams.size >= MAX_STREAM_CANDIDATES || url in streams) {
            false
        } else {
            streams.add(url)
        }
    }

    private fun sameSite(host: String?, embedHost: String): Boolean {
        val target = host?.lowercase()?.removePrefix("www.") ?: return false
        val source = embedHost.lowercase().removePrefix("www.")
        return target == source || target.endsWith(".$source")
    }

    private fun isTrustedHostAlias(sourceHost: String, targetHost: String): Boolean {
        val source = sourceHost.lowercase().removePrefix("www.")
        val target = targetHost.lowercase().removePrefix("www.")
        return (source in VIDFAST_HOST_ALIASES && target in VIDFAST_HOST_ALIASES) ||
            (source in VIDEASY_HOST_ALIASES && target in VIDEASY_HOST_ALIASES) ||
            (source in VID_SRC_HOST_ALIASES && target in VID_SRC_HOST_ALIASES)
    }

    private class EmbedDiagnostics {
        val startedAt = SystemClock.elapsedRealtime()
        val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val loadedResourceCount = java.util.concurrent.atomic.AtomicInteger(0)
        val manifestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val blockedNavigation = java.util.concurrent.atomic.AtomicInteger(0)
        val webErrorCount = java.util.concurrent.atomic.AtomicInteger(0)
        val sslErrorCount = java.util.concurrent.atomic.AtomicInteger(0)
        val lastMainFrame = AtomicReference<String?>(null)
        val lastError = AtomicReference("none")
    }

    private fun metricsSafeSize(webView: WebView): String = "${webView.width}x${webView.height}"

    private companion object {
        // vixsrc.to serves its HLS master playlist from /playlist/<id>?token=... (no .m3u8 in the
        // URL); its variant playlists carry a type= parameter.
        fun isStreamUrl(lower: String): Boolean = listOf(".m3u8", ".mpd", ".mp4", ".m4v").any(lower::contains) ||
            (lower.contains("/playlist/") && !lower.contains("type="))

        const val TIMEOUT_MS = 35_000L
        const val MAX_SUBTITLES = 20
        const val MAX_STREAM_CANDIDATES = 8
        const val MAX_VALIDATION_ATTEMPTS = 2
        const val MAX_SAFE_REDIRECTS = 10
        val NUDGE_DELAYS_MS = listOf(1_500L, 3_500L, 6_000L, 9_000L, 13_000L, 18_000L)
        val SUBTITLE_EXTENSIONS = listOf(".vtt", ".srt")
        val SUBTITLE_SKIP = listOf("thumb", "sprite", "storyboard", "preview")
        val VIDFAST_HOST_ALIASES = setOf(
            "www.vidfast.pro",
            "vidfast.pro",
            "vidfast.vc",
            "player.vidfast.vc",
            "player.vidfast.pro",
        )
        val VIDEASY_HOST_ALIASES = setOf(
            "www.videasy.net",
            "videasy.net",
            "www.videasy.to",
            "videasy.to",
            "player.videasy.net",
            "player.videasy.to",
        )

        // VidSrc publishes a rotating set of official embed mirrors. Only allow
        // navigation between these exact domains; unrelated ad redirects remain blocked.
        val VID_SRC_HOST_ALIASES = setOf("vidsrc.sh", "vidsrc2.ru", "vidsrc.ir")

        const val PLAY_JS =
            "(function(){try{var v=document.querySelector('video');if(v){v.muted=true;if(v.play)v.play();}" +
                "['.jw-icon-display','.vjs-big-play-button','.plyr__control--overlaid','.play-button'," +
                "'[aria-label*=\"lay\" i]','#play','.fp-play'].forEach(function(s){" +
                "var e=document.querySelector(s);if(e)e.click();});}catch(e){}})();"
    }
}
