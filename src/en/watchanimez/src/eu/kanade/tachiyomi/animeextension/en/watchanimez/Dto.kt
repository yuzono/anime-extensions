package eu.kanade.tachiyomi.animeextension.en.watchanimez

import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup

@Serializable
class ApiResponse<T>(val results: T)

@Serializable
class AnimePage(
    val hasNextPage: Boolean = false,
    val results: List<Anime> = emptyList(),
)

@Serializable
class Anime(
    val id: Int,
    private val title: Title,
    private val description: String? = null,
    private val coverImage: Cover? = null,
    private val bannerImage: String? = null,
    val format: String? = null,
    private val status: String? = null,
    private val episodes: Int? = null,
    private val season: String? = null,
    private val seasonYear: Int? = null,
    private val genres: List<String>? = null,
    private val averageScore: Int? = null,
    private val nextAiringEpisode: NextAiring? = null,
) {
    fun toSAnime() = SAnime.create().apply {
        url = id.toString()
        title = this@Anime.title.preferred
        thumbnail_url = coverImage?.url
    }

    fun toDetails() = toSAnime().apply {
        background_url = bannerImage
        genre = genres?.joinToString()
        status = parseStatus()
        description = buildString {
            this@Anime.description?.let { append(Jsoup.parseBodyFragment(it).wholeText().trim(), "\n\n") }
            averageScore?.takeIf { it > 0 }?.let { append("Score: ", it, "%\n") }
            format?.takeIf { it != "UNKNOWN" }?.let { append("Format: ", it.replace('_', ' '), "\n") }
            seasonYear?.let { year ->
                val name = season?.lowercase()?.replaceFirstChar { it.uppercase() }
                append("Season: ", listOfNotNull(name, year).joinToString(" "), "\n")
            }
            this@Anime.title.alternatives().takeIf { it.isNotEmpty() }?.let { append("Other titles: ", it.joinToString(), "\n") }
        }.trim()
        initialized = true
    }

    // Listings served from MyAnimeList use its names, e.g. FINISHED_AIRING.
    private fun parseStatus() = when (status) {
        "RELEASING", "CURRENTLY_AIRING" -> SAnime.ONGOING
        "FINISHED", "FINISHED_AIRING" -> SAnime.COMPLETED
        "CANCELLED" -> SAnime.CANCELLED
        "HIATUS" -> SAnime.ON_HIATUS
        else -> SAnime.UNKNOWN
    }

    val isUpcoming get() = status == "NOT_YET_RELEASED" || status == "NOT_YET_AIRED"

    /**
     * The number of aired episodes. [lastDated] is the latest episode whose air date has passed, and
     * [nextDated] the first one after it with an air date to come. [listed] is the number of episodes the site
     * lists, for shows with no other hint.
     */
    fun airedEpisodes(lastDated: Int, nextDated: Int?, listed: Int): Int {
        val next = nextAiringEpisode
        // An unknown total is 0.
        val total = episodes?.takeIf { it > 0 }
        return when {
            // A finished show can still carry a stale next episode.
            parseStatus() == SAnime.COMPLETED && total != null -> total
            // The total can be the planned one.
            next == null && nextDated != null -> nextDated - 1
            next == null -> maxOf(total ?: 0, lastDated).takeIf { it > 0 } ?: listed
            next.airingAt * 1000 > System.currentTimeMillis() -> next.episode - 1
            else -> maxOf(next.episode, lastDated)
        }
    }
}

@Serializable
class Title(
    private val romaji: String? = null,
    private val english: String? = null,
    private val native: String? = null,
    private val userPreferred: String? = null,
) {
    private val all get() = listOfNotNull(userPreferred, english, romaji, native).filter { it.isNotBlank() }

    val preferred get() = all.first()

    fun alternatives() = all.distinct().drop(1)
}

@Serializable
class Cover(
    private val extraLarge: String? = null,
    private val large: String? = null,
    private val medium: String? = null,
) {
    val url get() = extraLarge ?: large ?: medium
}

@Serializable
class NextAiring(
    val episode: Int,
    val airingAt: Long,
)

@Serializable
class EpisodeList(
    val malId: Int? = null,
    val tmdbId: Int? = null,
    val seasonNumber: Int? = null,
    val total: Int? = null,
    val episodes: List<EpisodeInfo> = emptyList(),
)

@Serializable
class EpisodeInfo(
    val number: Int,
    private val title: String? = null,
    val description: String? = null,
    private val image: String? = null,
    private val imageSource: String? = null,
    val airDate: String? = null,
) {
    /** The site fills in missing titles with the episode number. */
    val name get() = title?.takeIf { it.isNotBlank() && it != "Episode $number" }

    val thumbnail get() = image?.takeIf { imageSource != "cover" }
}

@Serializable
class Relations(val relations: List<Relation> = emptyList())

@Serializable
class Relation(
    val relationType: String? = null,
    val node: Anime,
)

@Serializable
class Recommendations(val results: List<Recommendation> = emptyList())

@Serializable
class Recommendation(val mediaRecommendation: Anime? = null)

@Serializable
class FlixCloudServers(
    val sub: List<FlixCloudServer> = emptyList(),
    val dub: List<FlixCloudServer> = emptyList(),
)

@Serializable
class FlixCloudServer(
    val serverName: String,
    val dataLink: String,
    val hardsub: Boolean = false,
)

@Serializable
class MirrorList(val episodes: List<Mirror> = emptyList())

@Serializable
class Mirror(
    val episode: Int? = null,
    val variant: String? = null,
    @SerialName("voe_url") val voeUrl: String? = null,
)

@Serializable
class BlakiteResponse(
    val success: Boolean = false,
    val data: BlakiteData? = null,
)

@Serializable
class BlakiteData(
    val dataId: String? = null,
    val qid: Int? = null,
    val format: String? = null,
    val ranges: String? = null,
)
