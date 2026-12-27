package aniyomi.lib.episodemetadatafetcher

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ============================== AniList ===============================

@Serializable
internal class AniListSearchVariables(val search: String)

@Serializable
internal class AniListPageData(@SerialName("Page") val page: AniListPage? = null)

@Serializable
internal class AniListPage(val media: List<AniListMedia> = emptyList())

@Serializable
internal class AniListMedia(
    val id: Int? = null,
    val idMal: Int? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val title: AniListTitle? = null,
    val synonyms: List<String?>? = null,
    val popularity: Int? = null,
)

@Serializable
internal class AniListTitle(
    val english: String? = null,
    val romaji: String? = null,
    val native: String? = null,
)

// =============================== Kitsu ================================

@Serializable
internal class KitsuAnimeList(val data: List<KitsuAnime> = emptyList())

@Serializable
internal class KitsuAnime(
    val id: String,
    val attributes: KitsuAnimeAttributes? = null,
)

@Serializable
internal class KitsuAnimeAttributes(
    val canonicalTitle: String? = null,
    val synopsis: String? = null,
    val description: String? = null,
    val titles: Map<String, String?>? = null,
    val abbreviatedTitles: List<String?>? = null,
    val coverImage: KitsuImage? = null,
    val popularityRank: Int? = null,
)

@Serializable
internal class KitsuImage(
    val original: String? = null,
    val large: String? = null,
)

@Serializable
internal class KitsuMappingList(
    val data: List<KitsuMapping> = emptyList(),
    val included: List<KitsuIncluded>? = null,
)

@Serializable
internal class KitsuMapping(val attributes: KitsuMappingAttributes? = null)

@Serializable
internal class KitsuMappingAttributes(
    val externalSite: String? = null,
    val externalId: String? = null,
)

@Serializable
internal class KitsuIncluded(
    val id: String,
    val type: String,
)

@Serializable
internal class KitsuEpisodeList(
    val data: List<KitsuEpisode> = emptyList(),
    val links: KitsuLinks? = null,
)

@Serializable
internal class KitsuEpisode(val attributes: KitsuEpisodeAttributes? = null)

@Serializable
internal class KitsuEpisodeAttributes(
    val number: Int? = null,
    val canonicalTitle: String? = null,
    val description: String? = null,
    val synopsis: String? = null,
    val thumbnail: KitsuImage? = null,
    val airdate: String? = null,
)

@Serializable
internal class KitsuLinks(val next: String? = null)

// =============================== Jikan ================================

@Serializable
internal class JikanAnimeList(val data: List<JikanAnime> = emptyList())

@Serializable
internal class JikanAnime(
    @SerialName("mal_id") val malId: Int? = null,
    val title: String? = null,
    val members: Int? = null,
    val synopsis: String? = null,
    val images: JikanImages? = null,
    @SerialName("title_english") val titleEnglish: String? = null,
    @SerialName("title_japanese") val titleJapanese: String? = null,
    @SerialName("title_synonyms") val titleSynonyms: List<String?>? = null,
)

@Serializable
internal class JikanImages(val jpg: JikanImage? = null)

@Serializable
internal class JikanImage(@SerialName("large_image_url") val largeImageUrl: String? = null)

// ============================== Ani.zip ===============================

@Serializable
internal class AniZipResponse(
    val titles: Map<String, String?>? = null,
    val episodes: Map<String, AniZipEpisode>? = null,
    val images: List<AniZipImage>? = null,
    val mappings: AniZipMappings? = null,
)

@Serializable
internal class AniZipEpisode(
    val title: Map<String, String?>? = null,
    val overview: String? = null,
    val summary: String? = null,
    val image: String? = null,
    val airDate: String? = null,
    val airdate: String? = null,
)

@Serializable
internal class AniZipImage(
    val coverType: String? = null,
    val url: String? = null,
)

// The ids are numbers, except imdb_id and themoviedb_id, which are strings
@Serializable
internal class AniZipMappings(
    @SerialName("mal_id") val malId: JsonPrimitive? = null,
    @SerialName("anilist_id") val anilistId: JsonPrimitive? = null,
    @SerialName("anidb_id") val anidbId: JsonPrimitive? = null,
    @SerialName("imdb_id") val imdbId: JsonPrimitive? = null,
    @SerialName("themoviedb_id") val tmdbId: JsonPrimitive? = null,
    @SerialName("thetvdb_id") val tvdbId: JsonPrimitive? = null,
    // TV, MOVIE, OVA, ONA, SPECIAL…
    val type: String? = null,
)

internal fun JsonPrimitive?.toId(): String? = this?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" }

// ======================= Cinemeta (Stremio/IMDb) ======================

@Serializable
internal class CinemetaCatalog(val metas: List<CinemetaMeta> = emptyList())

@Serializable
internal class CinemetaMeta(
    val id: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    val name: String? = null,
    val year: String? = null,
    val releaseInfo: String? = null,
    val description: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val released: String? = null,
    val videos: List<CinemetaVideo>? = null,
)

@Serializable
internal class CinemetaMetaResponse(val meta: CinemetaMeta? = null)

@Serializable
internal class CinemetaVideo(
    val season: Int? = null,
    val episode: Int? = null,
    val number: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val released: String? = null,
)

// =============================== TVMaze ===============================

@Serializable
internal class TvMazeShow(
    val name: String? = null,
    val premiered: String? = null,
    @SerialName("_embedded") val embedded: TvMazeEmbedded? = null,
)

@Serializable
internal class TvMazeEmbedded(val episodes: List<TvMazeEpisode> = emptyList())

@Serializable
internal class TvMazeEpisode(
    val season: Int? = null,
    val number: Int? = null,
    val name: String? = null,
    val summary: String? = null,
    val image: TvMazeImage? = null,
    val airdate: String? = null,
)

@Serializable
internal class TvMazeImage(
    val original: String? = null,
    val medium: String? = null,
)

// ================================ TMDB =================================

@Serializable
internal class TmdbSearch(val results: List<TmdbResult> = emptyList())

@Serializable
internal class TmdbResult(
    val id: Int,
    @SerialName("media_type") val mediaType: String? = null,
    val name: String? = null,
    val title: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("vote_count") val voteCount: Int? = null,
    @SerialName("genre_ids") val genreIds: List<Int>? = null,
    val overview: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
)

// TV shows list their alternative titles in `results`, movies in `titles`
@Serializable
internal class TmdbAlternativeTitles(
    val results: List<TmdbAlternativeTitle>? = null,
    val titles: List<TmdbAlternativeTitle>? = null,
)

@Serializable
internal class TmdbAlternativeTitle(val title: String? = null)

@Serializable
internal class TmdbDetails(
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
)

@Serializable
internal class TmdbSeason(val episodes: List<TmdbEpisode> = emptyList())

@Serializable
internal class TmdbEpisode(
    @SerialName("episode_number") val episodeNumber: Int,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("still_path") val stillPath: String? = null,
    @SerialName("air_date") val airDate: String? = null,
)
