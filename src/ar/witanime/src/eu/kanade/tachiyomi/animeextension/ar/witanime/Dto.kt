package eu.kanade.tachiyomi.animeextension.ar.witanime

import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
class NewEpisodesDto(
    val html: String = "",
    val hasOlder: Boolean = false,
)

// An empty group comes as [] instead of {}.
@Serializable
class SourcesDto(
    // Only set by the WebView; the site itself doesn't send it here.
    val csrfToken: String = "",
    private val players: JsonElement? = null,
    private val downloads: JsonElement? = null,
) {
    val streams get() = players.toSources()
    val files get() = downloads.toSources()

    private fun JsonElement?.toSources(): Map<String, List<SourceDto>> = (this as? JsonObject)?.parseAs() ?: emptyMap()
}

@Serializable
class SourceDto(
    val token: String,
    val label: String = "",
    val version: String = "sub",
    val lang: String = "jp",
)

@Serializable
class TokenData(
    val token: String,
    val download: Boolean,
    val watchUrl: String,
    val csrfToken: String,
    val webView: Boolean = false,
)
