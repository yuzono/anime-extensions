package eu.kanade.tachiyomi.animeextension.ru.anixart

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers

internal val QUALITY_URL = Regex("""\[(\d{3,4})p?\](https?://[^\s,"']+)""")
internal val LIBRIA_EPISODE = Regex("\"?id\"?\\s*:\\s*\"s(\\d+)\"[\\s\\S]*?\"?file\"?\\s*:\\s*\"([^\"]+)\"")
internal val ASHDI_FILE = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""")

internal fun parseLibriaVideos(html: String, number: Float, prefix: String, headers: Headers): List<Video> {
    val videos = mutableListOf<Video>()
    for (match in LIBRIA_EPISODE.findAll(html)) {
        val episodeNumber = match.groupValues[1].toFloatOrNull() ?: continue
        if (episodeNumber != number) continue
        val file = match.groupValues[2].replace("\\/", "/")
        for (quality in QUALITY_URL.findAll(file)) {
            val label = "${quality.groupValues[1]}p"
            videos += Video(
                videoUrl = quality.groupValues[2],
                videoTitle = "$prefix ($label Libria)",
                resolution = label.removeSuffix("p").toIntOrNull(),
                headers = headers,
            )
        }
    }
    return videos
}

internal fun parseAshdiVideo(html: String, prefix: String, headers: Headers): List<Video> = ASHDI_FILE.findAll(html).mapNotNull { match ->
    val url = match.groupValues[1].replace("\\/", "/")
    Video(videoUrl = url, videoTitle = "$prefix (Ashdi)", headers = headers)
}.toList()
