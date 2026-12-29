package keiyoushi.source

import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource

internal object AppFeatures {
    /** Animiru's mpv opens `okhttp://` urls through the source (extensions-lib 18). */
    val animiruMpvStreams: Boolean by lazy { hasMethod("createMPVStreamFactory") }

    /** Animiru runs the source's proxy itself (extensions-lib 17). */
    val animiruHttpServer: Boolean by lazy { hasMethod("createHttpServer") }

    private fun hasMethod(name: String) = runCatching { AnimeHttpSource::class.java.getMethod(name) }.isSuccess
}
