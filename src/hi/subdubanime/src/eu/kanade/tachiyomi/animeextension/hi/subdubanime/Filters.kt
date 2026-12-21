package eu.kanade.tachiyomi.animeextension.hi.subdubanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class SelectFilter(
    displayName: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    val value get() = vals[state].second
}

class TypeFilter :
    SelectFilter(
        "Type",
        arrayOf(
            "All" to "",
            "Series" to TYPE_SERIES,
            "Movie" to TYPE_MOVIE,
            "Drama" to TYPE_DRAMA,
        ),
    )

class LanguageFilter :
    SelectFilter(
        "Language",
        arrayOf(
            "All" to "",
            "Hindi Dubbed (Official)" to "ORG",
            "Hindi Fan Dubbed" to "Fandub",
            "Hindi Subbed" to "Hindi Subbed",
            "English Dubbed" to "English Dubbed",
            "English Subbed" to "English Subbed",
        ),
    )

class StatusFilter :
    SelectFilter(
        "Status",
        arrayOf(
            "All" to "",
            "Ongoing" to "ongoing",
            "Completed" to "completed",
        ),
    )

class SortFilter :
    SelectFilter(
        "Sort by",
        arrayOf(
            "Latest updated" to SORT_UPDATED,
            "Rating" to SORT_RATING,
            "Title (A-Z)" to SORT_TITLE_ASC,
            "Title (Z-A)" to SORT_TITLE_DESC,
        ),
    )

class GenreCheckBox(name: String) : AnimeFilter.CheckBox(name)

class GenreFilter : AnimeFilter.Group<GenreCheckBox>("Genres", GENRES.map(::GenreCheckBox)) {
    val included get() = state.filter { it.state }.map { it.name }
}

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Filters also apply to text search"),
    TypeFilter(),
    LanguageFilter(),
    StatusFilter(),
    SortFilter(),
    GenreFilter(),
)

const val TYPE_SERIES = "Series"
const val TYPE_MOVIE = "Movie"
const val TYPE_DRAMA = "Drama"

const val SORT_UPDATED = "updated"
const val SORT_RATING = "rating"
const val SORT_TITLE_ASC = "title_asc"
const val SORT_TITLE_DESC = "title_desc"

private val GENRES = listOf(
    "Action",
    "Action & Adventure",
    "Adventure",
    "Animation",
    "Comedy",
    "Crime",
    "Drama",
    "Family",
    "Fantasy",
    "History",
    "Horror",
    "Kids",
    "Music",
    "Mystery",
    "Romance",
    "Sci-Fi & Fantasy",
    "Science Fiction",
    "Thriller",
    "War",
    "War & Politics",
)
