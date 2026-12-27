package eu.kanade.tachiyomi.animeextension.en.lunar

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/** Some subtitle hosts want another Referer or Origin than the video, whose headers the player sends for every track. */
class SubtitleInterceptor : StreamInterceptor {

    override fun handles(url: HttpUrl): Boolean = refererFor(url) != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val referer = refererFor(request.url) ?: return chain.proceed(request)
        return chain.proceed(
            request.newBuilder()
                .header("Referer", "$referer/")
                .header("Origin", referer)
                .build(),
        )
    }

    private fun refererFor(url: HttpUrl): String? = when {
        url.host.endsWith(".mysubsplay.com") -> "https://megaplay.buzz"
        url.host == "subst.krussdomi.com" -> "https://krussdomi.com"
        url.host == "api.lunarx.cz" && url.pathSegments.last() == "subtitles" -> "https://lunarx.cz"
        else -> null
    }
}
