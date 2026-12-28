package keiyoushi.source.stream

import okhttp3.HttpUrl
import okhttp3.Interceptor

/**
 * Interceptor for video streams, e.g. decrypting segments. Videos, tracks and playlist urls it
 * [handles] are served through the source's client, so players outside OkHttp get the same response.
 */
interface StreamInterceptor : Interceptor {
    fun handles(url: HttpUrl): Boolean

    /**
     * For [keiyoushi.source.AniSource], don't override: starts the bundled proxy and returns its port.
     * Being reachable only from here lets R8 drop the server from sources without an interceptor.
     */
    fun startSelfProxy(): Int = SelfProxy.ensureStarted()
}
