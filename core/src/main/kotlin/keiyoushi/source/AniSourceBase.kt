@file:OptIn(AnimiruOnly::class)

package keiyoushi.source

import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.MPVStreamable
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.source.stream.AnimiruProxyServer
import keiyoushi.source.stream.MpvStreams
import keiyoushi.source.stream.StreamSources

/**
 * Keeps [HttpServer] and [MPVStreamable] out of [AniSource]: Anikku reflects over its methods
 * (`checkHasHosters`) and has no such classes.
 */
abstract class AniSourceBase internal constructor() : AnimeHttpSource() {

    internal abstract fun servesStreams(): Boolean

    final override fun createHttpServer(): HttpServer? {
        if (!servesStreams() || !AppFeatures.animiruHttpServer) return null
        StreamSources.register(this as AniSource)
        return AnimiruProxyServer()
    }

    final override fun createMPVStreamFactory(): ((String) -> MPVStreamable)? {
        if (!servesStreams() || !AppFeatures.animiruMpvStreams) return null
        val source = this as AniSource
        return { uri -> MpvStreams.open(source, uri) }
    }
}
