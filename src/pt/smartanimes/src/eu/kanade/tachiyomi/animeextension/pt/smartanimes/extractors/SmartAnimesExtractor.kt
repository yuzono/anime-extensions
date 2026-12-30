package eu.kanade.tachiyomi.animeextension.pt.smartanimes.extractors

import android.util.Log
import aniyomi.lib.googledriveplayerextractor.GoogleDrivePlayerExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.utils.bodyString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import kotlin.time.Duration.Companion.seconds

class SmartAnimesExtractor(private val client: OkHttpClient, private val headers: Headers) {
    private val tag by lazy { javaClass.simpleName }
    private val gdriveExtractor by lazy { GoogleDrivePlayerExtractor(client, headers) }
    private val sendNowExtractor by lazy { SendNowExtractor(client, headers) }

    suspend fun videosFromUrl(url: String, name: String): List<Video> {
        Log.d(tag, "videosFromUrl: ${url.toHttpUrlOrNull()?.host ?: "unknown"}")

        val rateLimitClient = client.newBuilder()
            .rateLimit(1, interval = 8.seconds)
            .followRedirects(false)
            .build()

        val (token, ref) = rateLimitClient.newCall(GET(url, headers)).await().use {
            val url = it.header("location")?.toHttpUrlOrNull()

            url?.queryParameter("a") to url?.queryParameter("u")
        }

        if (token == null || ref == null) {
            Log.w(tag, "token and ref not found")
            return emptyList()
        }

        val finalUrl = "https://${url.toHttpUrl().host}/gate/callback?token=$token&ref=$ref"
        val sourceUrl = rateLimitClient.get(finalUrl, headers).bodyString()
            .substringAfter("location.href=\"", "")
            .substringBefore("\"")
            .replace("\\", "")
            .ifEmpty {
                Log.w(tag, "sourceUrl not found")
                return emptyList()
            }

        Log.d(tag, "Resolved source host: ${sourceUrl.toHttpUrlOrNull()?.host ?: "unknown"}")

        return when {
            "drive.google.com" in sourceUrl -> {
                Log.d(tag, "Delegating to GoogleDrivePlayerExtractor")
                gdriveExtractor.videosFromUrl(sourceUrl)
            }
            "send.now" in sourceUrl -> {
                Log.d(tag, "Delegating to SendNowExtractor")
                sendNowExtractor.videosFromUrl(sourceUrl, name)
            }

            else -> {
                Log.e(tag, "Unknown source host: $sourceUrl")
                emptyList()
            }
        }
    }
}
