package eu.kanade.tachiyomi.animeextension.hi.watchanimeworld

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

internal fun getWatchAnimeWorldFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores the filters, and a language ignores the other filters"),
    LanguageFilter(),
    AnimeFilter.Separator(),
    GenresFilter(),
    QueryFilter("Status", "status", STATUSES),
    QueryFilter("Type", "type", TYPES),
    QueryFilter("Sub/Dub", "sub", SUBS),
    QueryFilter("Order by", "order", ORDERS),
)

internal open class UriPartFilter(name: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

internal class LanguageFilter : UriPartFilter("Audio language", LANGUAGES)

internal class QueryFilter(name: String, val param: String, vals: Array<Pair<String, String>>) : UriPartFilter(name, vals)

internal class GenresFilter : AnimeFilter.Group<AnimeFilter.CheckBox>("Genres", GENRES.map { CheckBoxVal(it.first) }) {
    val selected get() = state.filter { it.state }.map { box -> GENRES.first { it.first == box.name }.second }
}

private class CheckBoxVal(name: String) : AnimeFilter.CheckBox(name)

private val LANGUAGES = arrayOf(
    "Any" to "",
    "Bengali" to "bengali",
    "Chinese" to "chinese",
    "English" to "english",
    "Hindi" to "hindi",
    "Japanese" to "japanese",
    "Kannada" to "kannada",
    "Malayalam" to "malayalam",
    "Marathi" to "marathi",
    "Tamil" to "tamil",
    "Telugu" to "telugu",
)

private val GENRES = arrayOf(
    "Action" to "action",
    "Adventure" to "adventure",
    "Comedy" to "comedy",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Fantasy" to "fantasy",
    "Hentai" to "hentai",
    "Horror" to "horror",
    "Mahou Shoujo" to "mahou-shoujo",
    "Mecha" to "mecha",
    "Music" to "music",
    "Mystery" to "mystery",
    "Psychological" to "psychological",
    "Romance" to "romance",
    "Sci-Fi" to "sci-fi",
    "Shounen" to "shounen",
    "Slice of Life" to "slice-of-life",
    "Sports" to "sports",
    "Supernatural" to "supernatural",
    "Thriller" to "thriller",
)

private val STATUSES = arrayOf(
    "All" to "",
    "Ongoing" to "ongoing",
    "Completed" to "completed",
    "Upcoming" to "upcoming",
    "Hiatus" to "hiatus",
)

private val TYPES = arrayOf(
    "All" to "",
    "TV" to "tv",
    "OVA" to "ova",
    "Movie" to "movie",
    "Live Action" to "live action",
    "Special" to "special",
    "BD" to "bd",
    "ONA" to "ona",
    "Music" to "music",
)

private val SUBS = arrayOf(
    "All" to "",
    "Sub" to "sub",
    "Dub" to "dub",
    "Raw" to "raw",
)

private val ORDERS = arrayOf(
    "Popular" to "popular",
    "Latest update" to "update",
    "Latest added" to "latest",
    "Rating" to "rating",
    "A-Z" to "title",
    "Z-A" to "titlereverse",
)
