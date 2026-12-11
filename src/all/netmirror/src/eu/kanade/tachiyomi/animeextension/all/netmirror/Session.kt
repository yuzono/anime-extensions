package eu.kanade.tachiyomi.animeextension.all.netmirror

import android.content.SharedPreferences
import android.util.Base64
import eu.kanade.tachiyomi.network.await
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 12; RMX2117 Build/SP1A.210812.016; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/147.0.7727.55 Mobile Safari/537.36 /OS.Gatu v3.0"
internal const val APP_REQUESTED_WITH = "app.netmirror.netmirrornew"

private const val NEWTV_OTP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.Gatu v1.0"
internal const val NEWTV_PLAYER_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.GatuNewTV v1.0"
internal const val NEWTV_REQUESTED_WITH = "NetmirrorNewTV v1.0"

/** Runs [block], returning [default] on any failure but cancellation. */
internal inline fun <T> attempt(default: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    default
}

/**
 * The site's `t_hash_t` session cookie, shared by every source of the extension. Without it the
 * API answers with an ad wall and playlists point at streams that don't exist.
 */
internal class SessionCookie(private val preferences: SharedPreferences) {

    private val mutex = Mutex()

    /** The cookie requests are sent with, empty until one is acquired. */
    @Volatile
    var value: String = preferences.getString(KEY_COOKIE, null).orEmpty()
        private set

    /** The saved cookie, or a new one when it is missing, expired or equal to [stale]. */
    suspend fun get(client: OkHttpClient, baseUrl: String, stale: String? = null): String = mutex.withLock {
        val saved = preferences.getString(KEY_COOKIE, null).orEmpty()
        val savedAt = preferences.getLong(KEY_TIMESTAMP, 0L)
        if (saved != stale && saved.isSessionCookie() && System.currentTimeMillis() - savedAt < COOKIE_TTL) {
            value = saved
            return@withLock saved
        }

        clear()
        val cookie = attempt("") { acquireFromVerify(client, baseUrl) }
            .ifEmpty { attempt("") { acquireFromAdWall(client, baseUrl) } }
        if (cookie.isNotEmpty()) {
            value = cookie
            preferences.edit()
                .putString(KEY_COOKIE, cookie)
                .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                .apply()
        }
        cookie
    }

    /** Forgets [failed], unless another request has already replaced it. */
    suspend fun clear(failed: String) = mutex.withLock {
        if (preferences.getString(KEY_COOKIE, null).orEmpty() == failed) clear()
    }

    fun clear() {
        value = ""
        preferences.edit()
            .remove(KEY_COOKIE)
            .remove(KEY_TIMESTAMP)
            .apply()
    }

    private fun String.isSessionCookie() = contains("::") || contains("%3A%3A")

    /** Answers the verification form, which sets the cookie in its redirect. */
    private suspend fun acquireFromVerify(client: OkHttpClient, baseUrl: String): String {
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val headers = Headers.Builder()
            .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
            .add("Accept-Language", "en-US,en;q=0.9")
            .add("Origin", baseUrl)
            .add("Referer", "$baseUrl/verify2")
            .add("sec-ch-ua", "\"Google Chrome\";v=\"147\", \"Not.A/Brand\";v=\"8\", \"Chromium\";v=\"147\"")
            .add("sec-ch-ua-mobile", "?0")
            .add("sec-ch-ua-platform", "\"Windows\"")
            .add("Sec-Fetch-Dest", "document")
            .add("Sec-Fetch-Mode", "navigate")
            .add("Sec-Fetch-Site", "same-origin")
            .add("Sec-Fetch-User", "?1")
            .add("Upgrade-Insecure-Requests", "1")
            .add("User-Agent", USER_AGENT)
            .build()
        val body = FormBody.Builder()
            .add("g-recaptcha-response", UUID.randomUUID().toString())
            .build()
        val url = "$baseUrl/verify.php".toHttpUrl()

        return noRedirectClient.post(url, headers, body, ensureSuccess = false).use { response ->
            response.cookie(noRedirectClient, url)
        }
    }

    /** Opens the ad the home page asks for, then polls until the site counts it as watched. */
    private suspend fun acquireFromAdWall(client: OkHttpClient, baseUrl: String): String {
        val homeUrl = "$baseUrl/mobile/home?app=1"
        val homeHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("X-Requested-With", APP_REQUESTED_WITH)
            .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        val homeHtml = client.get(homeUrl, homeHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).bodyString()

        val addHash = ADDHASH_REGEX.find(homeHtml)?.groupValues?.get(1)
        if (addHash.isNullOrEmpty()) return ""
        val query = QUERY_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "ffr455"
        val adSite = AD_SITE_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "userver"
        val adBase = AD_BASE_REGEX.find(homeHtml)?.groupValues?.get(1)
            ?.let { AD_BASE_SITE_REGEX.replace(it, adSite).replace("\"", "").replace("'", "").trim() }
            ?.takeIf { it.startsWith("http") }
            ?: "https://$adSite.${baseUrl.toHttpUrl().host}/"

        attempt(Unit) {
            val pingClient = client.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val pingHeaders = homeHeaders.newBuilder()
                .removeAll("Accept")
                .add("Referer", homeUrl)
                .build()
            val pingUrl = "$adBase?$query=$addHash&a=y&t=${Math.random()}"
            pingClient.get(pingUrl, pingHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).close()
        }

        val pollClient = client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val verifyUrl = "$baseUrl/mobile/verify2.php".toHttpUrl()
        val verifyHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Referer", homeUrl)
            .build()
        val body = FormBody.Builder()
            .addEncoded("verify", addHash)
            .build()

        repeat(6) { round ->
            delay(if (round == 0) 2500L else 3000L)
            val cookie = attempt("") {
                pollClient.post(verifyUrl, verifyHeaders, body, ensureSuccess = false).use { response ->
                    if (response.body.string().contains("All Done")) {
                        response.cookie(pollClient, verifyUrl)
                    } else {
                        ""
                    }
                }
            }
            if (cookie.isNotEmpty()) return cookie
        }
        return ""
    }

    private fun Response.cookie(client: OkHttpClient, url: HttpUrl): String = headers("Set-Cookie")
        .firstNotNullOfOrNull { header ->
            header.substringAfter("t_hash_t=", "").substringBefore(";").trim().takeIf { it.isNotEmpty() }
        }
        ?: client.cookieJar.loadForRequest(url).firstOrNull { it.name == "t_hash_t" }?.value.orEmpty()

    companion object {
        private const val KEY_COOKIE = "cookie"
        private const val KEY_TIMESTAMP = "cookie_timestamp"
        private const val COOKIE_TTL = 12 * 60 * 60 * 1000L

        private val ADDHASH_REGEX = Regex("""data-addhash="([^"]+)"""")
        private val QUERY_REGEX = Regex("""(?:var\s+)?Qury\s*=\s*["']([^"']+)["']""")
        private val AD_SITE_REGEX = Regex("""(?:var\s+)?Vsite2\s*=\s*["']([^"']+)["']""")
        private val AD_BASE_REGEX = Regex("""var\s+Msite\s*=\s*([^;]+);""")
        private val AD_BASE_SITE_REGEX = Regex("""\s*\+?\s*Vsite2\s*\+?\s*""")
    }
}

/** The API of the site's TV app, whose streams play in full where the mobile ones are cut short. */
internal class NewTvApi(private val preferences: SharedPreferences, private val json: Json) {

    private val mutex = Mutex()
    private var apiBase = ""
    private var apiBaseTimestamp = 0L
    private var token = ""
    private var tokenTimestamp = 0L

    private val apiHeaders = Headers.Builder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Cache-Control", "no-cache, no-store, must-revalidate")
        .add("Pragma", "no-cache")
        .add("Expires", "0")
        .add("User-Agent", NEWTV_PLAYER_USER_AGENT)
        .add("X-Requested-With", NEWTV_REQUESTED_WITH)
        .build()

    /** The stream of [episodeId] and the referer it plays with, or null when there is none. */
    suspend fun player(client: OkHttpClient, episodeId: String, ott: String): Pair<String, String>? {
        val base = apiBase(client)
        var userToken = token(client, base, refresh = false).ifEmpty { return null }
        repeat(2) { round ->
            if (round == 1) userToken = token(client, base, refresh = true).ifEmpty { return null }
            val request = Request.Builder()
                .url("$base/newtv/player.php?id=$episodeId")
                .headers(apiHeaders)
                .header("Ott", ott)
                .header("Usertoken", userToken)
                .build()
            val player = attempt(null) {
                client.newCall(request).await().use { response ->
                    if (response.isSuccessful) response.parseAs<NewTvPlayerResponse>(json) else null
                }
            }
            val videoLink = player?.videoLink?.replace("\\", "")?.trim()
            if (!videoLink.isNullOrEmpty()) return videoLink to player.referer?.replace("\\", "")?.trim().orEmpty()
        }
        return null
    }

    private suspend fun apiBase(client: OkHttpClient): String = mutex.withLock {
        val now = System.currentTimeMillis()
        if (apiBase.isNotEmpty() && now - apiBaseTimestamp < API_BASE_TTL) return@withLock apiBase
        val saved = preferences.getString(KEY_API_BASE, null)
        val savedAt = preferences.getLong(KEY_API_BASE_TIMESTAMP, 0L)
        if (!saved.isNullOrEmpty() && now - savedAt < API_BASE_TTL) {
            apiBase = saved
            apiBaseTimestamp = savedAt
            return@withLock saved
        }

        // Bounded: unreachable domains would otherwise add up their timeouts before playback
        val discovered = withTimeoutOrNull(DISCOVERY_TIMEOUT) {
            DISCOVERY_DOMAINS.firstNotNullOfOrNull { domain ->
                attempt(null) {
                    val url = "${domain.decodeBase64().trimEnd('/')}/checknewtv.php"
                    client.get(url, apiHeaders, CacheControl.FORCE_NETWORK).parseAs<NewTvCheckResponse>(json)
                        .tokenHash?.decodeBase64()?.trimEnd('/')
                        ?.takeIf { it.startsWith("https://") }
                }
            }
        }
        apiBase = discovered ?: DEFAULT_API_BASE
        apiBaseTimestamp = now
        // The default isn't saved, so discovery runs again on the next start
        if (discovered != null) {
            preferences.edit()
                .putString(KEY_API_BASE, discovered)
                .putLong(KEY_API_BASE_TIMESTAMP, now)
                .apply()
        }
        apiBase
    }

    private suspend fun token(client: OkHttpClient, base: String, refresh: Boolean): String = mutex.withLock {
        if (!refresh && token.isNotEmpty() && System.currentTimeMillis() - tokenTimestamp < TOKEN_TTL) {
            return@withLock token
        }
        val headers = Headers.Builder()
            .add("Accept", "application/json, text/plain, */*")
            .add("Cache-Control", "no-cache, no-store, must-revalidate")
            .add("Expires", "0")
            .add("Otp", "111111")
            .add("Pragma", "no-cache")
            .add("User-Agent", NEWTV_OTP_USER_AGENT)
            .build()
        val newToken = attempt("") {
            client.get("$base/newtv/otp.php", headers, CacheControl.FORCE_NETWORK)
                .parseAs<NewTvOtpResponse>(json).usertoken.orEmpty()
        }
        if (newToken.isNotEmpty()) {
            token = newToken
            tokenTimestamp = System.currentTimeMillis()
        }
        newToken
    }

    private fun String.decodeBase64(): String = attempt("") { String(Base64.decode(this, Base64.DEFAULT), Charsets.UTF_8) }

    companion object {
        private const val KEY_API_BASE = "newtv_api_base"
        private const val KEY_API_BASE_TIMESTAMP = "newtv_api_base_timestamp"
        private const val API_BASE_TTL = 12 * 60 * 60 * 1000L
        private const val TOKEN_TTL = 60 * 60 * 1000L
        private const val DISCOVERY_TIMEOUT = 20_000L
        private const val DEFAULT_API_BASE = "https://tv.imgcdn.kim"

        private val DISCOVERY_DOMAINS = listOf(
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy54eXo=",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3RzLmNvbQ==",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3QuYXBw",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmFydA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNj",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNsaWNr",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lmluaw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmxpdmU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnBybw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNob3A=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNpdGU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNwYWNl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnN0b3Jl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnZpcA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lndpa2k=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lnh5eg==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5hcnQ=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5jYw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbmZv",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbms=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5saXZl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5wcm8=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5zdG9yZQ==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy50b3A=",
        )
    }
}
