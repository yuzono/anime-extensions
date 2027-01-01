package eu.kanade.tachiyomi.animeextension.pt.animeito

import eu.kanade.tachiyomi.animeextension.pt.animeito.extractors.AnimeItoExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.useAsJsoup
import okhttp3.CacheControl
import org.jsoup.nodes.Element

@Source
abstract class AnimeIto : AnimeStream() {

    override val prefQualityValues = listOf("1080p", "720p", "480p", "360p", "240p")

    // ============================ Video Links =============================

    override val streamInterceptors: List<StreamInterceptor> = listOf(AnimeItoStreamInterceptor)

    override fun videoListSelector() = "ul.tabs_videos li"

    // The app loads each server through fetchVideoList, whose extractor may fall back to a WebView
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.get(getEpisodeUrl(episode), CacheControl.FORCE_NETWORK)
        .useAsJsoup()
        .let(::hosterListParse)

    override fun getHosterData(element: Element): String = element.attr("value")

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = getHosterUrl(hoster)
        return getVideoList(url, hoster.hosterName, hoster.hosterUrl)
    }

    private val animeitoExtractor by lazy { AnimeItoExtractor(client, headers) }

    private suspend fun getVideoList(url: String, name: String, episodeUrl: String): List<Video> = when {
        // Embed = googlevideo/blogger MP4; Prime = HLS (.image segments via m3u8server)
        "anidrive.click" in url -> animeitoExtractor.videosFromUrl(url, name, episodeUrl)
        else -> emptyList()
    }
}
