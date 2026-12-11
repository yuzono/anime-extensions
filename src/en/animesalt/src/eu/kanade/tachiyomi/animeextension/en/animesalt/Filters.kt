package eu.kanade.tachiyomi.animeextension.en.animesalt

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class QueryFilter(
    displayName: String,
    val key: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    val value get() = vals[state].second
}

class TypeFilter :
    QueryFilter(
        "Type",
        "type",
        arrayOf(
            "All" to "",
            "Popular" to "popular",
            "Trending" to "trending",
            "New Arrivals" to "new-arrivals",
            "Anime Movies" to "anime-movies",
            "Cartoon Series" to "cartoon-series",
            "Cartoon Movies" to "cartoon-movies",
        ),
    )

class AudioFilter :
    QueryFilter(
        "Audio",
        "audio",
        arrayOf(
            "All" to "",
            "Hindi" to "hindi",
            "English" to "english",
            "English Subtitle" to "english-subtitle",
            "Japanese" to "japanese",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
            "Malayalam" to "malayalam",
            "Multi" to "multi",
        ),
    )

class GenreFilter :
    QueryFilter(
        "Genre",
        "genre",
        arrayOf(
            "All" to "",
            "Action" to "action",
            "Action & Adventure" to "action-adventure",
            "Adult Cast" to "adult-cast",
            "Adventure" to "adventure",
            "Animation" to "animation",
            "Award Winning" to "award-winning",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "Gore" to "gore",
            "Historical" to "historical",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Kids" to "kids",
            "Mecha" to "mecha",
            "Military" to "military",
            "Movie" to "movie",
            "Music" to "music",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Reincarnation" to "reincarnation",
            "Romance" to "romance",
            "School" to "school",
            "Sci-Fi" to "sci-fi",
            "Sci-Fi & Fantasy" to "sci-fi-fantasy",
            "Science Fiction" to "science-fiction",
            "Seinen" to "seinen",
            "Shounen" to "shounen",
            "Slice of Life" to "slice-of-life",
            "Sports" to "sports",
            "Super Power" to "super-power",
            "Supernatural" to "supernatural",
            "Survival" to "survival",
            "Suspense" to "suspense",
            "Thriller" to "thriller",
            "Time Travel" to "time-travel",
            "TV Movie" to "tv-movie",
            "Urban Fantasy" to "urban-fantasy",
            "War" to "war",
        ),
    )

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores filters"),
    TypeFilter(),
    AudioFilter(),
    GenreFilter(),
)
