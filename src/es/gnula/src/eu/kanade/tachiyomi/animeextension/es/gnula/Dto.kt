package eu.kanade.tachiyomi.animeextension.es.gnula

import eu.kanade.tachiyomi.animesource.model.SAnime
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

internal fun String?.toDate(): Long = DATE_FORMAT.tryParse(this)

// ============================== Listings ==============================

@Serializable
class ListingProps(val results: Results)

@Serializable
class Results(
    @SerialName("__typename") private val typename: String? = null,
    val pages: Int = 1,
    private val data: List<ListingItem>,
) {
    fun toSAnimeList(): List<SAnime> = data.map { it.toSAnime(typename) }
}

@Serializable
class ListingItem(
    private val titles: Titles,
    private val images: Images? = null,
    private val slug: Slug,
    private val url: ItemUrl? = null,
) {
    fun toSAnime(typename: String?): SAnime {
        // Search results carry their type in url.slug ("series/1396/breaking-bad"),
        // archive pages in the listing's typename.
        val isSeries = url?.slug?.startsWith("series/") ?: (typename == "PaginatedSerie")
        return SAnime.create().apply {
            url = "/${if (isSeries) "series" else "movies"}/${slug.name}"
            title = titles.name
            thumbnail_url = images?.poster?.replace("/original/", "/w342/")
        }
    }
}

@Serializable
class ItemUrl(val slug: String? = null)

@Serializable
class Titles(
    val name: String,
    val original: OriginalTitle? = null,
)

@Serializable
class OriginalTitle(val name: String? = null)

@Serializable
class Images(val poster: String? = null)

@Serializable
class Slug(val name: String)

@Serializable
class NamedItem(val name: String? = null)

// ============================== Details ==============================

@Serializable
class PostProps(val post: Post)

@Serializable
class Post(
    val titles: Titles,
    val images: Images? = null,
    val overview: String? = null,
    val genres: List<NamedItem> = emptyList(),
    val cast: Cast? = null,
    val releaseDate: String? = null,
    val players: Players? = null,
    val seasons: List<Season> = emptyList(),
)

@Serializable
class Cast(
    val acting: List<NamedItem> = emptyList(),
    val directing: List<NamedItem> = emptyList(),
)

@Serializable
class Season(
    val number: Int? = null,
    val episodes: List<SeasonEpisode> = emptyList(),
)

@Serializable
class SeasonEpisode(
    val title: String? = null,
    val number: Int? = null,
    val releaseDate: String? = null,
    val slug: EpisodeSlug,
)

@Serializable
class EpisodeSlug(
    val name: String,
    val season: String,
    val episode: String,
)

// ============================== Players ==============================

@Serializable
class EpisodeProps(val episode: EpisodePlayers)

@Serializable
class EpisodePlayers(val players: Players? = null)

@Serializable
class Players(
    val latino: List<Player> = emptyList(),
    val spanish: List<Player> = emptyList(),
    val english: List<Player> = emptyList(),
)

@Serializable
class Player(
    val cyberlocker: String = "",
    val result: String = "",
)
