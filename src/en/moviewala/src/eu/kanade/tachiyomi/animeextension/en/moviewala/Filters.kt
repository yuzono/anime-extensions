package eu.kanade.tachiyomi.animeextension.en.moviewala

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            "Any" to "",
            "Action" to "action",
            "Action & Adventure" to "action-and-adventure",
            "Adventure" to "adventure",
            "Animation" to "animation",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Documentary" to "documentary",
            "Drama" to "drama",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "History" to "history",
            "Horror" to "horror",
            "Kids" to "kids",
            "Music" to "music",
            "Mystery" to "mystery",
            "Reality" to "reality",
            "Romance" to "romance",
            "Sci-Fi & Fantasy" to "sci-fi-and-fantasy",
            "Science Fiction" to "science-fiction",
            "Soap" to "soap",
            "Talk" to "talk",
            "Thriller" to "thriller",
            "TV Movie" to "tv-movie",
            "War" to "war",
            "War & Politics" to "war-and-politics",
            "Western" to "western",
        ),
    )

class SectionFilter :
    UriPartFilter(
        "Section",
        arrayOf(
            "Recently added" to "browse",
            "Trending" to "trends",
            "Upcoming" to "upcoming",
            "Must-watch" to "must-watch-movies",
            "Bollywood" to "bollywood-movies",
            "Hollywood" to "hollywood-movies",
            "Bangla cinema" to "bangla-cinema",
            "Korean dramas" to "korean-dramas",
            "South Indian" to "south-indian-movies",
        ),
    )

class YearFilter :
    UriPartFilter(
        "Year",
        arrayOf("Any" to "") + (Calendar.getInstance().get(Calendar.YEAR) downTo 1950).map { it.toString() to it.toString() },
    )

class SortFilter :
    UriPartFilter(
        "Sort",
        arrayOf(
            "Recently added" to "",
            "Release date" to "latest",
        ),
    )

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores filters"),
    AnimeFilter.Header("A genre overrides the section"),
    GenreFilter(),
    SectionFilter(),
    AnimeFilter.Separator(),
    AnimeFilter.Header("Year and sort apply to Recently added only"),
    YearFilter(),
    SortFilter(),
)
