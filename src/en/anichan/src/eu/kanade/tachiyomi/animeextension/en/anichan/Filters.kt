package eu.kanade.tachiyomi.animeextension.en.anichan

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class UriPartFilter(
    displayName: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class SortFilter :
    UriPartFilter(
        "Sort by",
        arrayOf(
            "Most popular" to "POPULARITY_DESC",
            "Highest rated" to "SCORE_DESC",
            "Newest" to "START_DATE_DESC",
            "Title A-Z" to "TITLE",
        ),
    )

class FormatFilter :
    UriPartFilter(
        "Format",
        arrayOf(
            "Any" to "",
            "TV" to "TV",
            "TV Short" to "TV_SHORT",
            "Movie" to "MOVIE",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Special" to "SPECIAL",
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            "Any" to "",
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Upcoming" to "NOT_YET_RELEASED",
            "Cancelled" to "CANCELLED",
        ),
    )

class SeasonFilter :
    UriPartFilter(
        "Season",
        arrayOf(
            "Any" to "",
            "Winter" to "WINTER",
            "Spring" to "SPRING",
            "Summer" to "SUMMER",
            "Fall" to "FALL",
        ),
    )

class YearFilter : AnimeFilter.Text("Year")

class GenreCheckBox(name: String) : AnimeFilter.CheckBox(name)

class GenreFilter : AnimeFilter.Group<GenreCheckBox>("Genres", GENRES.map(::GenreCheckBox)) {
    val included get() = state.filter { it.state }.map { it.name }
}

private val GENRES = listOf(
    "Action",
    "Adventure",
    "Comedy",
    "Drama",
    "Ecchi",
    "Fantasy",
    "Horror",
    "Mahou Shoujo",
    "Mecha",
    "Music",
    "Mystery",
    "Psychological",
    "Romance",
    "Sci-Fi",
    "Slice of Life",
    "Sports",
    "Supernatural",
    "Thriller",
)

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search combines with the filters below"),
    SortFilter(),
    FormatFilter(),
    StatusFilter(),
    SeasonFilter(),
    YearFilter(),
    GenreFilter(),
)
