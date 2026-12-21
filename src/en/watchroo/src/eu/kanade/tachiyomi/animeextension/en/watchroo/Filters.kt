package eu.kanade.tachiyomi.animeextension.en.watchroo

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull
import okhttp3.HttpUrl

class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("Movies", "TV Shows")) {
    val type get() = if (state == 1) TV else MOVIE
}

private class Sort(val name: String, val movieKey: String, val tvKey: String, val minVotes: Int?)

private val SORTS = listOf(
    Sort("Popularity", "popularity.desc", "popularity.desc", null),
    Sort("Release date", "primary_release_date.desc", "first_air_date.desc", 10),
    Sort("Rating", "vote_average.desc", "vote_average.desc", 300),
    Sort("Title", "title.asc", "name.asc", 50),
)

class SortFilter : AnimeFilter.Select<String>("Sort by", SORTS.map { it.name }.toTypedArray())

class YearFilter : AnimeFilter.Text("Year")

class Genre(name: String, val id: String) : AnimeFilter.CheckBox(name)

open class GenreGroup(name: String, genres: List<Pair<String, String>>) : AnimeFilter.Group<Genre>(name, genres.map { Genre(it.first, it.second) }) {
    val selectedIds get() = state.filter { it.state }.map { it.id }
}

class MovieGenreFilter : GenreGroup("Movie genres", MOVIE_GENRES)

class TvGenreFilter : GenreGroup("TV genres", TV_GENRES)

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Filters are ignored when searching by text"),
    TypeFilter(),
    SortFilter(),
    YearFilter(),
    AnimeFilter.Header("Only the genres of the selected type apply"),
    MovieGenreFilter(),
    TvGenreFilter(),
)

/** Adds the filters' parameters to a TMDB `discover/<type>` url. */
fun HttpUrl.Builder.applyFilters(type: String, filters: AnimeFilterList, today: String): HttpUrl.Builder = apply {
    val sort = SORTS[filters.firstInstanceOrNull<SortFilter>()?.state ?: 0]
    addQueryParameter("sort_by", if (type == MOVIE) sort.movieKey else sort.tvKey)
    sort.minVotes?.let { addQueryParameter("vote_count.gte", it.toString()) }
    // Unreleased titles have no stream yet.
    addQueryParameter(if (type == MOVIE) "primary_release_date.lte" else "first_air_date.lte", today)

    filters.firstInstanceOrNull<YearFilter>()?.state?.trim()?.toIntOrNull()?.let {
        addQueryParameter(if (type == MOVIE) "primary_release_year" else "first_air_date_year", it.toString())
    }

    val genres = if (type == MOVIE) {
        filters.firstInstanceOrNull<MovieGenreFilter>()
    } else {
        filters.firstInstanceOrNull<TvGenreFilter>()
    }?.selectedIds.orEmpty()
    if (genres.isNotEmpty()) addQueryParameter("with_genres", genres.joinToString(","))
}

private val MOVIE_GENRES = listOf(
    "Action" to "28",
    "Adventure" to "12",
    "Animation" to "16",
    "Comedy" to "35",
    "Crime" to "80",
    "Documentary" to "99",
    "Drama" to "18",
    "Family" to "10751",
    "Fantasy" to "14",
    "History" to "36",
    "Horror" to "27",
    "Music" to "10402",
    "Mystery" to "9648",
    "Romance" to "10749",
    "Science Fiction" to "878",
    "TV Movie" to "10770",
    "Thriller" to "53",
    "War" to "10752",
    "Western" to "37",
)

private val TV_GENRES = listOf(
    "Action & Adventure" to "10759",
    "Animation" to "16",
    "Comedy" to "35",
    "Crime" to "80",
    "Documentary" to "99",
    "Drama" to "18",
    "Family" to "10751",
    "Kids" to "10762",
    "Mystery" to "9648",
    "News" to "10763",
    "Reality" to "10764",
    "Sci-Fi & Fantasy" to "10765",
    "Soap" to "10766",
    "Talk" to "10767",
    "War & Politics" to "10768",
    "Western" to "37",
)
