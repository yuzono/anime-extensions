package eu.kanade.tachiyomi.animeextension.en.watchanimez

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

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
            "Most popular" to "popularity",
            "Trending" to "trending",
            "Top rated" to "score",
            "Recently updated" to "updated",
        ),
    )

// The API takes a single genre.
class GenreFilter : SelectFilter("Genre", "genre", arrayOf("All" to "") + GENRES.map { it to it })

class FormatFilter :
    SelectFilter(
        "Format",
        "format",
        arrayOf(
            "All" to "",
            "TV Series" to "TV",
            "TV Short" to "TV_SHORT",
            "Movie" to "MOVIE",
            "Special" to "SPECIAL",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Music Video" to "MUSIC",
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
            "Not Yet Released" to "NOT_YET_RELEASED",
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

class YearFilter : AnimeFilter.Text("Year (e.g. 2024)")

fun getFilters() = AnimeFilterList(
    SortFilter(),
    GenreFilter(),
    FormatFilter(),
    StatusFilter(),
    SeasonFilter(),
    YearFilter(),
)

private val GENRES = arrayOf(
    "Action",
    "Adult Cast",
    "Adventure",
    "Anthropomorphic",
    "Avant Garde",
    "Award Winning",
    "Boys Love",
    "CGDCT",
    "Childcare",
    "Combat Sports",
    "Comedy",
    "Crossdressing",
    "Delinquents",
    "Detective",
    "Drama",
    "Ecchi",
    "Educational",
    "Erotica",
    "Fantasy",
    "Gag Humor",
    "Girls Love",
    "Gore",
    "Gourmet",
    "Harem",
    "Hentai",
    "High Stakes Game",
    "Historical",
    "Horror",
    "Idols (Female)",
    "Idols (Male)",
    "Isekai",
    "Iyashikei",
    "Josei",
    "Kids",
    "Love Polygon",
    "Love Status Quo",
    "Magical Sex Shift",
    "Mahou Shoujo",
    "Martial Arts",
    "Mecha",
    "Medical",
    "Military",
    "Music",
    "Mystery",
    "Mythology",
    "Organized Crime",
    "Otaku Culture",
    "Parody",
    "Performing Arts",
    "Pets",
    "Psychological",
    "Racing",
    "Reincarnation",
    "Reverse Harem",
    "Romance",
    "Samurai",
    "School",
    "Sci-Fi",
    "Seinen",
    "Shoujo",
    "Shounen",
    "Showbiz",
    "Slice of Life",
    "Space",
    "Sports",
    "Strategy Game",
    "Super Power",
    "Supernatural",
    "Survival",
    "Suspense",
    "Team Sports",
    "Thriller",
    "Time Travel",
    "Urban Fantasy",
    "Vampire",
    "Video Game",
    "Villainess",
    "Visual Arts",
    "Workplace",
)
