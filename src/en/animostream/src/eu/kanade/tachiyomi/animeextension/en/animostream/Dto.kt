package eu.kanade.tachiyomi.animeextension.en.animostream

import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One server link of a movie or an episode, in the language it is dubbed in. */
class PlayerLink(
    val language: String?,
    val server: String?,
    val url: String,
)

/** `mediaData` of a movie post: language key to its servers. */
@Serializable
class MediaLanguageDto(
    val name: String? = null,
    val servers: Map<String, MediaServerDto>,
)

@Serializable
class MediaServerDto(
    val name: String? = null,
    val link: String,
)

/** Blogger feed of one post, for its labels. */
@Serializable
class FeedDto(
    val feed: FeedContentDto,
)

@Serializable
class FeedContentDto(
    val entry: List<FeedEntryDto> = emptyList(),
)

@Serializable
class FeedEntryDto(
    val category: List<FeedCategoryDto> = emptyList(),
)

@Serializable
class FeedCategoryDto(
    val term: String,
)

class SeasonData(
    val key: String,
    /** Episode labels of the older layout, which lists them next to the servers. */
    private val episodeLabels: List<String>?,
    private val languages: List<LanguageLinks>,
) {
    val number: Int? = key.trimStart('s', 'S').toIntOrNull()

    val episodeCount: Int = episodeLabels?.size
        ?: languages.maxOfOrNull { language -> language.servers.maxOfOrNull { it.second.size } ?: 0 }
        ?: 0

    fun episodeLabel(index: Int): String = episodeLabels?.getOrNull(index) ?: "${index + 1}"

    fun links(index: Int): List<PlayerLink> = languages.flatMap { language ->
        language.servers.mapNotNull { (server, urls) ->
            urls.getOrNull(index)
                ?.takeIf { it.isNotBlank() }
                ?.let { PlayerLink(language.name, server, it) }
        }
    }
}

class LanguageLinks(
    val name: String?,
    val servers: List<Pair<String, List<String>>>,
)

/**
 * Parses the `animeData` object of a series post. Two layouts are in use:
 * `{"s1": {"hindi": {"name": "Hindi Dub", "servers": {"abyss": [...]}}}}`, where the
 * `servers` wrapper is optional, and the older `{"s1": {"episodes": [...], "abyss": [...]}}`.
 */
fun parseAnimeData(json: String): List<SeasonData> = json.parseAs<Map<String, JsonObject>>()
    .map { (key, season) ->
        val episodes = season["episodes"] as? JsonArray
        if (episodes != null) {
            SeasonData(
                key = key,
                episodeLabels = episodes.map { it.stringContent().orEmpty() },
                languages = listOf(LanguageLinks(null, season.filterKeys { it != "episodes" }.serverLinks())),
            )
        } else {
            SeasonData(
                key = key,
                episodeLabels = null,
                languages = season.values.mapNotNull { language ->
                    val obj = language as? JsonObject ?: return@mapNotNull null
                    val servers = obj["servers"] as? JsonObject ?: obj
                    LanguageLinks(obj["name"]?.stringContent(), servers.serverLinks())
                },
            )
        }
    }
    .sortedBy { it.number ?: Int.MAX_VALUE }

private fun Map<String, JsonElement>.serverLinks(): List<Pair<String, List<String>>> = mapNotNull { (server, links) ->
    (links as? JsonArray)?.let { array -> server to array.map { it.stringContent().orEmpty() } }
}

private fun JsonElement.stringContent(): String? = (this as? JsonPrimitive)?.contentOrNull
