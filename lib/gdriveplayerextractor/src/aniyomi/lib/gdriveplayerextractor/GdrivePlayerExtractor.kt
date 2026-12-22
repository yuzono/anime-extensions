package aniyomi.lib.gdriveplayerextractor

import android.util.Base64
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import kotlin.experimental.xor

class GdrivePlayerExtractor(private val client: OkHttpClient) {

    /**
     * Returns the player's HLS stream, if it has converted the file, and the original Google Drive file.
     *
     * The player's own MP4 links, which it uses for files that are not converted yet, are left out: they answer 404.
     */
    fun videosFromUrl(url: String, name: String, headers: Headers): List<Video> {
        val playerUrl = url.toHttpUrl().withMainDomain()
        val body = client.newCall(GET(playerUrl, headers)).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }
        val config = decodeConfig(body) ?: return emptyList()

        val title = "$PLAYER_NAME - $name"
        val subtitles = config["SUB"]?.let(playerUrl::resolve)?.let { listOf(Track(it.toString(), "Subtitles")) }.orEmpty()

        val hlsVideo = config["HLS"]?.let(playerUrl::resolve)?.let {
            Video(videoUrl = it.toString(), videoTitle = "$title (HLS)", subtitleTracks = subtitles)
        }

        val driveVideos = config["SWARM"]?.let { driveId ->
            // The HLS stream is still playable when Google Drive fails
            runCatching { GoogleDriveExtractor(client, headers).videosFromUrl(driveId, title) }.getOrNull()
        }.orEmpty().map { it.copy(subtitleTracks = subtitles) }

        return listOfNotNull(hlsVideo) + driveVideos
    }

    // Only the host may change: the query can hold links to the other domains, such as subtitles
    private fun HttpUrl.withMainDomain(): HttpUrl = newBuilder()
        .host(host.replace(REGEX_OTHER_DOMAIN, "gdriveplayer.to"))
        .build()

    /** The player's script is base64 text, XORed with the key next to it. Variables that are not set are left out. */
    private fun decodeConfig(body: String): Map<String, String>? {
        val (key, data) = REGEX_CONFIG.find(body)?.destructured ?: return null
        val keyBytes = key.toByteArray()
        val bytes = Base64.decode(data.unescapeSlashes(), Base64.DEFAULT)
        val script = ByteArray(bytes.size) { bytes[it] xor keyBytes[it % keyBytes.size] }.decodeToString()
        return REGEX_VARIABLE.findAll(script).associate { it.groupValues[1] to it.groupValues[2].unescapeSlashes() }
    }

    private fun String.unescapeSlashes() = replace("\\/", "/")

    companion object {
        private const val PLAYER_NAME = "GDRIVE"

        private val REGEX_OTHER_DOMAIN = Regex("""gdriveplayer\.(?:us|me)$""")
        private val REGEX_CONFIG = Regex("""="([^"]+)",\w+=atob\("([^"]+)"\)""")
        private val REGEX_VARIABLE = Regex("""\b(HLS|SUB|SWARM)="([^"]+)"""")
    }
}
