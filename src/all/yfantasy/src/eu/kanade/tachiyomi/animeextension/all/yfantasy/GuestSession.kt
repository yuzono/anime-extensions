package eu.kanade.tachiyomi.animeextension.all.yfantasy

import android.util.Log
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Unlocks what a guest may watch of a video, as the site does for a first visit: register a
 * throwaway anonymous account, claim the free first hidden segment, `continue` until the paywall,
 * then read the session, whose unlocked segments carry signed stream urls.
 */
class GuestSession(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val baseUrl: String,
) {
    suspend fun getSession(videoId: String): AnimeDto {
        val authHeaders = headers.newBuilder()
            .add("Authorization", "Bearer ${authenticate()}")
            .build()

        // The claim is rejected for some guests, while `continue` still unlocks the same segments
        try {
            claimFirstSegment(videoId, authHeaders)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(LOG_TAG, "Could not claim the first segment of $videoId", e)
        }

        unlockSegments(videoId, authHeaders)

        return readSession(videoId, authHeaders)
    }

    /** Registration is rate limited: a short wait is sat out, a longer one is reported. */
    private suspend fun authenticate(): String {
        val body = AuthRequestDto(UUID.randomUUID().toString(), LANGUAGE).toJsonRequestBody()

        return retry {
            val response = client.post("$baseUrl/api/auth/anonymous", headers, body, ensureSuccess = false)
            when {
                response.isSuccessful -> response.parseAs<AuthDto>()

                response.code == 429 -> {
                    val wait = runCatching { response.parseAs<RateLimitDto>().retryAfterSeconds }.getOrNull()
                    throw RateLimitedException(wait?.takeIf { it > 0 })
                }

                else -> {
                    response.close()
                    throw HttpException(response.code)
                }
            }
        }.sessionToken
    }

    /** Only the first hidden segment is claimable, any other one is rejected. */
    private suspend fun claimFirstSegment(videoId: String, authHeaders: Headers) {
        val body = ClaimRequestDto(videoId, segmentId(videoId, 1)).toJsonRequestBody()

        client.post("$baseUrl/api/me/guest-first-unlocks/claim", authHeaders, body).close()
    }

    /**
     * Each call unlocks the next segment while the starting coin balance covers it, then answers
     * 402 with a paywall, which ends the loop. Any other failure fails the session, which would
     * otherwise be kept with segments a guest can unlock still locked.
     */
    private suspend fun unlockSegments(videoId: String, authHeaders: Headers) {
        repeat(MAX_UNLOCKS) {
            val outcome = retry {
                val response = client.post("$baseUrl/api/videos/$videoId/continue", authHeaders, emptyBody, ensureSuccess = false)
                when {
                    response.code == 402 -> {
                        response.close()
                        null
                    }

                    response.isSuccessful -> response.parseAs<ContinueDto>().outcome

                    else -> {
                        response.close()
                        throw HttpException(response.code)
                    }
                }
            }
            if (outcome != OUTCOME_UNLOCK) return
        }
    }

    private suspend fun readSession(videoId: String, authHeaders: Headers): AnimeDto {
        val url = "$baseUrl/api/videos/$videoId/session".toHttpUrl().newBuilder()
            .addQueryParameter("language", LANGUAGE)
            .build()

        return retry { client.get(url, authHeaders).parseAs<AnimeDto>() }
    }

    /**
     * The account and session calls fail transiently often enough to be worth retrying, while a
     * client error is a permanent rejection that no retry can turn around.
     */
    private suspend fun <T> retry(block: suspend () -> T): T {
        repeat(MAX_ATTEMPTS - 1) { attempt ->
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitedException) {
                val seconds = e.seconds
                if (seconds != null && seconds > MAX_RATE_LIMIT_WAIT_SECONDS) throw e
                Log.w(LOG_TAG, "Rate limited, retrying")
                delay(seconds?.seconds ?: (RETRY_DELAY_MILLIS shl attempt).milliseconds)
            } catch (e: Exception) {
                if (e is HttpException && e.code in 400..499) throw e
                Log.w(LOG_TAG, "Attempt ${attempt + 1} failed, retrying", e)
                delay((RETRY_DELAY_MILLIS shl attempt).milliseconds)
            }
        }

        return block()
    }

    /** [seconds] is the wait the server asked for, if it did. */
    private class RateLimitedException(val seconds: Int?) : Exception("Too many guest sessions, try again " + if (seconds != null) "in $seconds seconds" else "later")

    companion object {
        private const val LOG_TAG = "YFantasy"
        private const val LANGUAGE = "en"
        private const val OUTCOME_UNLOCK = "unlock"
        private const val MAX_ATTEMPTS = 3
        private const val MAX_UNLOCKS = 10
        private const val MAX_RATE_LIMIT_WAIT_SECONDS = 10
        private const val RETRY_DELAY_MILLIS = 1000L
        private val emptyBody = ByteArray(0).toRequestBody()
    }
}
