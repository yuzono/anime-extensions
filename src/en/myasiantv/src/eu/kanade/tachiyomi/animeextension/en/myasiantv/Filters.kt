package eu.kanade.tachiyomi.animeextension.en.myasiantv

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull

open class UriPartFilter(
    displayName: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class CategoryFilter :
    UriPartFilter(
        "Category",
        arrayOf(
            Pair("Popular", POPULAR_PATH),
            Pair("Popular Ongoing", "popular-ongoing-series"),
            Pair("Recently Added", LATEST_PATH),
        ),
    )

class CountryFilter :
    UriPartFilter(
        "Country",
        arrayOf(
            Pair("All", ""),
            Pair("South Korea", "south-korea"),
            Pair("China", "china"),
            Pair("Japan", "japan"),
            Pair("Thailand", "thailand"),
            Pair("Taiwan", "taiwan"),
            Pair("Hong Kong", "hong-kong"),
            Pair("Philippines", "philippines"),
        ),
    )

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("All", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Business", "business"),
            Pair("Comedy", "comedy"),
            Pair("Crime", "crime"),
            Pair("Documentary", "documentary"),
            Pair("Drama", "drama"),
            Pair("Family", "family"),
            Pair("Fantasy", "fantasy"),
            Pair("Food", "food"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Law", "law"),
            Pair("Life", "life"),
            Pair("Mature", "mature"),
            Pair("Medical", "medical"),
            Pair("Melodrama", "melodrama"),
            Pair("Military", "military"),
            Pair("Music", "music"),
            Pair("Mystery", "mystery"),
            Pair("Political", "political"),
            Pair("Psychological", "psychological"),
            Pair("Romance", "romance"),
            Pair("Sci-Fi", "sci-fi"),
            Pair("Sitcom", "sitcom"),
            Pair("Sports", "sports"),
            Pair("Supernatural", "supernatural"),
            Pair("Thriller", "thriller"),
            Pair("War", "war"),
            Pair("Wuxia", "wuxia"),
            Pair("Youth", "youth"),
        ),
    )

internal const val POPULAR_PATH = "most-popular-drama"
internal const val LATEST_PATH = "recently-added-drama"

internal fun getFilterList() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores filters"),
    AnimeFilter.Header("Only one filter applies: genre, then country, then category"),
    GenreFilter(),
    CountryFilter(),
    CategoryFilter(),
)

/** The listing path the filters select: a genre, else a country, else the category. */
internal fun AnimeFilterList.toListingPath(): String {
    val genre = firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
    if (genre.isNotEmpty()) return "genres/$genre"
    val country = firstInstanceOrNull<CountryFilter>()?.toUriPart().orEmpty()
    if (country.isNotEmpty()) return "country/$country"
    return firstInstanceOrNull<CategoryFilter>()?.toUriPart() ?: POPULAR_PATH
}
