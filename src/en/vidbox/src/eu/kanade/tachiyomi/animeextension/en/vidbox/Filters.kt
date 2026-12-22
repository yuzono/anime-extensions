package eu.kanade.tachiyomi.animeextension.en.vidbox

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class UriPartFilter(name: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    UriPartFilter(
        "Type",
        arrayOf(
            "Movies" to MOVIE,
            "TV shows" to TV,
        ),
    )

class SortFilter :
    UriPartFilter(
        "Sort by",
        arrayOf(
            "Popularity" to "popularity",
            "Top rated" to "rating",
            "Newest" to "newest",
            "Most voted" to "votes",
        ),
    )

class GenreCheckBox(name: String, val id: String) : AnimeFilter.CheckBox(name)

open class GenreFilter(name: String, genres: List<Pair<String, String>>) : AnimeFilter.Group<GenreCheckBox>(name, genres.map { GenreCheckBox(it.first, it.second) }) {
    val selected get() = state.filter { it.state }.map { it.id }
}

class MovieGenreFilter : GenreFilter("Movie genres", MOVIE_GENRES)

class TvGenreFilter : GenreFilter("TV genres", TV_GENRES)

class YearFilter : AnimeFilter.Text("Year")

class RatingFilter :
    UriPartFilter(
        "Minimum rating",
        arrayOf(
            "Any" to "",
            "5+" to "5",
            "6+" to "6",
            "7+" to "7",
            "8+" to "8",
            "9+" to "9",
        ),
    )

fun vidboxFilters() = AnimeFilterList(
    AnimeFilter.Header("Filters are ignored when searching by text"),
    TypeFilter(),
    SortFilter(),
    YearFilter(),
    RatingFilter(),
    MovieGenreFilter(),
    TvGenreFilter(),
)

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
