package eu.kanade.tachiyomi.animeextension.en.lunar

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class SelectFilter(
    displayName: String,
    val param: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    val value get() = vals[state].second
}

class SortFilter :
    SelectFilter(
        "Sort by",
        "sort",
        arrayOf(
            "Default" to "",
            "Popularity" to "POPULARITY_DESC",
            "Trending" to "TRENDING_DESC",
            "Average score" to "SCORE_DESC",
            "Favourites" to "FAVOURITES_DESC",
            "Release date" to "START_DATE_DESC",
            "Recently updated" to "UPDATED_AT_DESC",
            "Title" to "TITLE_ROMAJI",
        ),
    )

class FormatFilter :
    SelectFilter(
        "Format",
        "format",
        arrayOf(
            "All" to "",
            "TV" to "TV",
            "TV Short" to "TV_SHORT",
            "Movie" to "MOVIE",
            "Special" to "SPECIAL",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Music" to "MUSIC",
        ),
    )

class StatusFilter :
    SelectFilter(
        "Status",
        "status",
        arrayOf(
            "All" to "",
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Not yet released" to "NOT_YET_RELEASED",
            "Cancelled" to "CANCELLED",
        ),
    )

class SeasonFilter :
    SelectFilter(
        "Season",
        "season",
        arrayOf(
            "All" to "",
            "Winter" to "WINTER",
            "Spring" to "SPRING",
            "Summer" to "SUMMER",
            "Fall" to "FALL",
        ),
    )

class CountryFilter :
    SelectFilter(
        "Country of origin",
        "countryOfOrigin",
        arrayOf(
            "All" to "",
            "Japan" to "JP",
            "China" to "CN",
            "South Korea" to "KR",
            "Taiwan" to "TW",
        ),
    )

class YearFilter : AnimeFilter.Text("Year")

class Genre(name: String) : AnimeFilter.TriState(name)

class GenreFilter : AnimeFilter.Group<Genre>("Genres", GENRES.map(::Genre)) {
    val included get() = state.filter { it.isIncluded() }.map { it.name }
    val excluded get() = state.filter { it.isExcluded() }.map { it.name }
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
