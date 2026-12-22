package eu.kanade.tachiyomi.animeextension.en.nepu

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull

internal const val SORT_POPULAR = "popular"
internal const val SORT_NEWEST = "newest"

internal fun nepuFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores the filters"),
    SortFilter(),
    TypeFilter(),
    CategoryFilter(),
    RatingFilter(),
    QualityFilter(),
    ReleasedFilter(),
)

internal fun AnimeFilterList.toDiscoveryFilter() = DiscoveryFilter(
    sorting = firstInstanceOrNull<SortFilter>()?.value ?: SORT_POPULAR,
    type = firstInstanceOrNull<TypeFilter>()?.value,
    category = firstInstanceOrNull<CategoryFilter>()?.value,
    imdb = firstInstanceOrNull<RatingFilter>()?.value,
    quality = firstInstanceOrNull<QualityFilter>()?.value,
    released = firstInstanceOrNull<ReleasedFilter>()?.value,
)

internal abstract class ValueFilter(name: String, private val options: Array<Pair<String, String?>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

internal class SortFilter :
    ValueFilter(
        "Sort by",
        arrayOf(
            "Popular" to SORT_POPULAR,
            "Newest" to SORT_NEWEST,
            "Release date" to "released",
            "IMDb rating" to "imdb",
        ),
    )

internal class TypeFilter :
    ValueFilter(
        "Type",
        arrayOf(
            "All" to null,
            "Movies" to "movie",
            "Shows" to "serie",
        ),
    )

internal class RatingFilter :
    ValueFilter(
        "IMDb rating",
        arrayOf<Pair<String, String?>>("All" to null) + (4..9).map { "$it and over" to "$it" },
    )

internal class QualityFilter :
    ValueFilter(
        "Quality",
        arrayOf<Pair<String, String?>>("All" to null) + listOf("4K", "3D", "Full HD", "SD", "SUB", "DUB").map { it to it },
    )

internal class ReleasedFilter :
    ValueFilter(
        "Released",
        arrayOf(
            "All" to null,
            "2020 and later" to "2020-2099",
            "2010 - 2019" to "2010-2019",
            "2000 - 2009" to "2000-2009",
            "1990 - 1999" to "1990-1999",
            "1980 - 1989" to "1980-1989",
            "Before 1980" to "1900-1979",
        ),
    )

internal class CategoryFilter :
    ValueFilter(
        "Category",
        arrayOf(
            "All" to null,
            "Anime movies (sub)" to "35",
            "Anime movies (dub)" to "36",
            "Anime shows (sub)" to "33",
            "Anime shows (dub)" to "37",
            "3D" to "32",
            "4K" to "31",
            "Action" to "1",
            "Action & Adventure" to "21",
            "Adventure" to "2",
            "Animation" to "3",
            "Comedy" to "4",
            "Crime" to "5",
            "Documentary" to "6",
            "Drama" to "7",
            "Family" to "8",
            "Fantasy" to "9",
            "History" to "10",
            "Horror" to "11",
            "Kids" to "22",
            "Music" to "12",
            "Mystery" to "13",
            "News" to "25",
            "Reality" to "24",
            "Romance" to "14",
            "Sci-Fi & Fantasy" to "20",
            "Science Fiction" to "15",
            "Soap" to "27",
            "Talk" to "26",
            "Thriller" to "16",
            "TV Movie" to "17",
            "War" to "18",
            "War & Politics" to "23",
            "Western" to "19",
        ),
    )
