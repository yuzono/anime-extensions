package eu.kanade.tachiyomi.animeextension.en.animesalt

import eu.kanade.tachiyomi.animesource.model.Hoster
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
class ServerDto(
    private val name: String = "",
    val url: String,
    private val lang: String = "",
) {
    // Server names repeat across hosts (several "HD-1"), so the host's name is added
    fun toHoster(index: Int) = Hoster(
        hosterUrl = url,
        hosterName = listOf(name.ifEmpty { "Server ${index + 1}" }, lang, hostLabel())
            .filter { it.isNotEmpty() }
            .joinToString(" · "),
    )

    private fun hostLabel(): String = url.toHttpUrlOrNull()?.host?.split('.')?.dropLast(1)?.lastOrNull().orEmpty()
}

class EpisodeTile(val slug: String, val name: String, val servers: List<ServerDto>)
