package eu.kanade.tachiyomi.animeextension.es.nartodrama

import keiyoushi.utils.parseAs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** An episode page. The player keeps its data in inline script constants rather than in the markup. */
class PlayerPage(private val html: String) {

    /** Every episode of the title. Usually only the one the page was opened for has its streams filled in. */
    val episodes: List<EpisodeItemDto> by lazy { episodesJson()?.parseAs<List<EpisodeItemDto>>().orEmpty() }

    /**
     * Endpoint the player calls when a stream is missing or dead, which asks the original platform for a new one.
     * Null when the page has no player.
     */
    fun refreshUrl(number: Int): HttpUrl? {
        val source = constant("refreshSourceBaseUrl")?.toHttpUrlOrNull() ?: return null
        // The main domain rejects this route, so the site sends it through its edge host.
        val edge = constant("refreshSourceEdgeBase")?.toHttpUrlOrNull() ?: return null
        return edge.newBuilder()
            .encodedPath("/e/rs${source.encodedPath}/$number/refresh-source")
            .encodedQuery(source.encodedQuery)
            .apply { constant("refreshSourceContextToken")?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("rs_ctx", it) } }
            .addQueryParameter("force", "1")
            .build()
    }

    private fun constant(name: String): String? {
        val start = html.indexOf("const $name = \"").takeIf { it >= 0 } ?: return null
        val quote = html.indexOf('"', start)
        return html.substring(quote, html.indexOf('"', quote + 1) + 1).parseAs<String>()
    }

    private fun episodesJson(): String? {
        val start = html.indexOf(EPISODES_START).takeIf { it >= 0 } ?: return null
        val open = start + EPISODES_START.length - 1
        var depth = 0
        var inString = false
        var index = open
        while (index < html.length) {
            when (html[index]) {
                '\\' -> index++
                '"' -> inString = !inString
                '[' -> if (!inString) depth++
                ']' -> if (!inString && --depth == 0) return html.substring(open, index + 1)
            }
            index++
        }
        return null
    }

    private companion object {
        const val EPISODES_START = "const episodeItemsRaw = ["
    }
}
