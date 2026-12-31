package eu.kanade.tachiyomi.animeextension.en.reanime

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import eu.kanade.tachiyomi.animeextension.en.reanime.FlixStreamInterceptor.Companion.flixCloudUrl
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.network.post
import keiyoushi.utils.applicationContext
import keiyoushi.utils.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.seconds

object FlixCloudDdl {

    class DdlData(
        val base: String,
        val fileId: String,
        val token: String,
        val resolution: String? = null,
        val sizeHuman: String? = null,
    ) {
        // Same sprites the HLS player shows for this file
        val thumbnailsVtt get() = "$base/thumbnails_vtt/$fileId"
    }

    private val PROGRESS_STATUS_REGEX = Regex(""""status":\s*"(\w+)"""")
    private val FILE_ID_REGEX = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""")
    private val JWT_REGEX = Regex("""eyJ[\w-]+\.[\w-]+\.[\w-]+""")
    private val FETCH_BASE_REGEX = Regex("""https://fetch\d*\.flixcloud\.cc""")
    private val RESOLUTION_REGEX = Regex("""(\d{3,4}p)(?![a-zA-Z])""", RegexOption.IGNORE_CASE)
    private val SIZE_REGEX = Regex("""\d+(\.\d+)?\s*(MB|GB)""", RegexOption.IGNORE_CASE)
    private const val PROGRESS_TIMEOUT_SECONDS = 30L

    suspend fun fetchMetadata(client: OkHttpClient, headers: Headers, aid: String, dataLink: String = ""): DdlData? {
        return try {
            val baseUrlForAid = if (dataLink.isNotBlank() && dataLink.startsWith("https://")) {
                try {
                    val httpUrl = dataLink.toHttpUrl()
                    val pathSegments = httpUrl.pathSegments.toMutableList()
                    if (pathSegments.size >= 2 && pathSegments[0] == "e") {
                        pathSegments[0] = "d"
                    }
                    httpUrl.newBuilder()
                        .encodedPath("/" + pathSegments.joinToString("/"))
                        .build()
                } catch (_: Exception) {
                    "$flixCloudUrl/d/$aid".toHttpUrl()
                }
            } else {
                "$flixCloudUrl/d/$aid".toHttpUrl()
            }

            val jsonUrl = baseUrlForAid.newBuilder()
                .addPathSegment("__data.json")
                .build()

            val dataBody = client.get(jsonUrl, headers).use { res ->
                if (!res.isSuccessful) return null
                res.body.string()
            }

            var fileId: String? = null
            var base: String? = null
            var resolution: String? = null
            var sizeHuman: String? = null
            var siteKey: String? = null
            var tokenPath: String? = null

            try {
                val jsonElement = dataBody.parseAs<JsonObject>()
                val nodes = jsonElement["nodes"]?.jsonArray
                val node1 = nodes?.getOrNull(1)?.jsonObject
                val dataArr = node1?.get("data")?.jsonArray
                if (dataArr != null) {
                    val downloadIdx = runCatching { dataArr.getOrNull(0)?.jsonObject?.get("download")?.jsonPrimitive?.intOrNull }.getOrNull()
                    val disabledIdx = downloadIdx?.let {
                        runCatching { dataArr.getOrNull(it)?.jsonObject?.get("disabled")?.jsonPrimitive?.intOrNull }.getOrNull()
                    }
                    if (disabledIdx != null && runCatching { dataArr.getOrNull(disabledIdx)?.jsonPrimitive?.booleanOrNull }.getOrNull() == true) {
                        return null
                    }
                    for (item in dataArr) {
                        val str = runCatching { item.jsonPrimitive.content }.getOrNull() ?: continue
                        if (FILE_ID_REGEX.matches(str)) {
                            fileId = str
                        } else if ((str.startsWith("https://fetch") || FETCH_BASE_REGEX.matches(str)) && !str.contains("/thumbnail/")) {
                            if (base == null) base = str
                        } else if (RESOLUTION_REGEX.matches(str)) {
                            resolution = str
                        } else if (SIZE_REGEX.matches(str)) {
                            sizeHuman = str
                        } else if (str.startsWith("0x4AAAAA")) {
                            siteKey = str
                        } else if (str.startsWith("/d/") && str.contains("token")) {
                            tokenPath = str
                        }
                    }
                }
            } catch (_: Exception) {}

            val resolvedFileId = fileId ?: FILE_ID_REGEX.find(dataBody)?.value ?: return null
            val resolvedBase = base ?: FETCH_BASE_REGEX.find(dataBody)?.value ?: flixCloudUrl
            val resolvedResolution = resolution ?: RESOLUTION_REGEX.find(dataBody)?.groupValues?.get(1)
            val resolvedSizeHuman = sizeHuman ?: SIZE_REGEX.find(dataBody)?.value
            val resolvedTokenPath = tokenPath ?: run {
                val v = baseUrlForAid.queryParameter("v") ?: "2"
                "/d/$aid/token?v=$v"
            }
            val resolvedSiteKey = siteKey

            val turnstileToken = if (!resolvedSiteKey.isNullOrBlank()) {
                runCatching { getTurnstileToken(resolvedSiteKey, baseUrlForAid.toString()) }.getOrNull()
                    ?: return null
            } else {
                null
            }

            val tokenPostUrl = "$flixCloudUrl$resolvedTokenPath"
            val postPayload = if (turnstileToken != null) {
                mapOf("token" to turnstileToken).toJsonString().toJsonBody()
            } else {
                "{}".toJsonBody()
            }

            val tokenRespBody = client.post(tokenPostUrl, headers, postPayload, ensureSuccess = false).use { res ->
                if (!res.isSuccessful) return null
                res.body.string()
            }

            val token = JWT_REGEX.find(tokenRespBody)?.value ?: return null

            DdlData(resolvedBase, resolvedFileId, token, resolvedResolution, resolvedSizeHuman)
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun getTurnstileToken(siteKey: String, originUrl: String): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val webView = WebView(applicationContext)
            var resumed = false

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

            class Bridge(private val onMessage: (String) -> Unit) {
                @JavascriptInterface
                fun postMessage(message: String) {
                    onMessage(message)
                }
            }

            webView.addJavascriptInterface(
                Bridge { message ->
                    if (message.startsWith("token:") && !resumed) {
                        resumed = true
                        val token = message.removePrefix("token:")
                        if (continuation.isActive) continuation.resumeWith(Result.success(token))
                        cleanup(webView)
                    } else if (message.startsWith("error:") && !resumed) {
                        resumed = true
                        if (continuation.isActive) continuation.resumeWith(Result.success(null))
                        cleanup(webView)
                    }
                },
                "turnstileBridge",
            )

            val html = """
                <!DOCTYPE html>
                <html>
                <head>
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                </head>
                <body>
                    <div id="challenge"></div>
                    <script>
                        function onTurnstileLoad() {
                            turnstile.render('#challenge', {
                                sitekey: '$siteKey',
                                callback: function (token) {
                                    window.turnstileBridge.postMessage('token:' + token);
                                },
                                'error-callback': function (e) {
                                    window.turnstileBridge.postMessage('error:' + String(e || 'unknown'));
                                }
                            });
                        }
                    </script>
                    <script src="https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=onTurnstileLoad"></script>
                </body>
                </html>
            """.trimIndent()

            webView.loadDataWithBaseURL(originUrl, html, "text/html", "utf-8", null)

            Handler(Looper.getMainLooper()).postDelayed({
                if (!resumed) {
                    resumed = true
                    if (continuation.isActive) continuation.resumeWith(Result.success(null))
                    cleanup(webView)
                }
            }, 25_000)

            continuation.invokeOnCancellation {
                cleanup(webView)
            }
        }
    }

    private fun cleanup(webView: WebView) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    suspend fun resolveUrl(client: OkHttpClient, headers: Headers, data: DdlData): String? {
        val progressClient = client.newBuilder()
            .connectTimeout(10.seconds)
            .readTimeout(PROGRESS_TIMEOUT_SECONDS.seconds)
            .callTimeout((PROGRESS_TIMEOUT_SECONDS + 2L).seconds)
            .build()

        var ready = false
        var attempts = 0
        while (!ready && attempts < 2) {
            ready = pollDownloadReady(progressClient, headers, data.base, data.fileId, data.token)
            attempts++
        }

        return if (ready) "${data.base}/download/${data.fileId}?token=${data.token}" else null
    }

    private suspend fun pollDownloadReady(client: OkHttpClient, headers: Headers, base: String, fileId: String, token: String): Boolean {
        return try {
            client.newCall(
                Request.Builder().url("$base/download/$fileId/progress?token=$token").headers(headers).build(),
            ).awaitSuccess().use { res ->
                if (!res.isSuccessful) return false

                // The progress endpoint is an SSE stream that stays open after
                // sending an update; read line-by-line instead of buffering it all.
                val source = res.body.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    when (PROGRESS_STATUS_REGEX.find(line)?.groupValues?.get(1)) {
                        "ready" -> return true
                        "failed" -> return false
                    }
                }
                false
            }
        } catch (_: Exception) {
            // Timeout or connection failure while the file was still building
            false
        }
    }
}
