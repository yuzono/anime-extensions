package eu.kanade.tachiyomi.animeextension.en.animex

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * The player sends the video's headers with its subtitles, but the site also lists other servers'
 * subtitles, and each subtitle host only accepts its own Referer.
 */
class SubtitleInterceptor : StreamInterceptor {
    override fun handles(url: HttpUrl) = refererOf(url) != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val referer = refererOf(chain.request().url) ?: return chain.proceed(chain.request())
        // hls.dramahot.top refuses any request with an Origin
        return chain.proceed(chain.request().newBuilder().header("Referer", referer).removeHeader("Origin").build())
    }

    private fun refererOf(url: HttpUrl): String? = when {
        url.host.endsWith(".mysubsplay.com") || url.host.endsWith(".emeralddrift.world") -> "https://megaplay.buzz/"
        url.host == "subst.krussdomi.com" -> "https://krussdomi.com/"
        url.host == "hls.dramahot.top" && url.encodedPath.endsWith(".vtt") -> "https://animex.one/"
        else -> null
    }
}
