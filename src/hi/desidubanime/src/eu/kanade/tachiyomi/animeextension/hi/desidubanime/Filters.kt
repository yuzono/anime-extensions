package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

class LanguageFilter : AnimeFilter.Select<String>("Language", LANGUAGES.map { it.first }.toTypedArray()) {
    val slug get() = LANGUAGES[state].second
}

class SortFilter :
    AnimeFilter.Sort(
        "Sort by",
        SORTS.map { it.first }.toTypedArray(),
        AnimeFilter.Sort.Selection(1, false),
    ) {
    val orderBy get() = SORTS[state?.index ?: 0].second
    val order get() = if (state?.ascending == true) "ASC" else "DESC"
}

class CheckBoxOption(name: String, val value: String) : AnimeFilter.CheckBox(name)

open class CheckBoxGroup(name: String, val param: String, options: List<Pair<String, String>>) : AnimeFilter.Group<CheckBoxOption>(name, options.map { CheckBoxOption(it.first, it.second) }) {
    val checked get() = state.filter { it.state }.map { it.value }
}

class TypeFilter : CheckBoxGroup("Type", "type[]", TYPES)

class StatusFilter : CheckBoxGroup("Status", "status[]", STATUSES)

class GenreFilter : CheckBoxGroup("Genre", "genre[]", GENRES)

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("A language shows its whole list: it ignores the search text and the other filters"),
    LanguageFilter(),
    AnimeFilter.Separator(),
    SortFilter(),
    TypeFilter(),
    StatusFilter(),
    GenreFilter(),
)

private val LANGUAGES = listOf(
    "Any" to "",
    "Hindi" to "hindi",
    "Tamil" to "tamil",
    "Telugu" to "telugu",
    "Bengali" to "bengali",
    "Malayalam" to "malayalam",
    "Kannada" to "kannada",
    "English" to "english",
    "Japanese" to "japanese",
    "Korean" to "korean",
)

private val SORTS = listOf(
    "Default" to "",
    "Popularity" to "popular",
    "Updated" to "updated",
    "Title" to "title",
    "Release date" to "date",
    "Rating" to "rating",
    "Favorites" to "favorite",
)

private val TYPES = listOf(
    "TV" to "tv",
    "Movie" to "movie",
    "ONA" to "ona",
    "OVA" to "ova",
    "Special" to "special",
)

private val STATUSES = listOf(
    "Airing" to "airing",
    "Completed" to "completed",
    "Upcoming" to "upcoming",
    "Not yet released" to "not-yet-released",
    "On break" to "break",
    "Unknown" to "unknown",
)

private val GENRES = listOf(
    "Action" to "action",
    "Action & Adventure" to "action-adventure",
    "Adult Cast" to "adult-cast",
    "Adventure" to "adventure",
    "Animation" to "animation",
    "Anthropomorphic" to "anthropomorphic",
    "Award Winning" to "award-winning",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Crossdressing" to "crossdressing",
    "Detective" to "detective",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Educational" to "educational",
    "Family" to "family",
    "Fantasy" to "fantasy",
    "Gag Humor" to "gag-humor",
    "Gore" to "gore",
    "Gourmet" to "gourmet",
    "Harem" to "harem",
    "High Stakes Game" to "high-stakes-game",
    "Historical" to "historical",
    "History" to "history",
    "Horror" to "horror",
    "Idols (Male)" to "idols-male",
    "Isekai" to "isekai",
    "Kids" to "kids",
    "Love Polygon" to "love-polygon",
    "Love Status Quo" to "love-status-quo",
    "Magical Sex Shift" to "magical-sex-shift",
    "Mahou Shoujo" to "mahou-shoujo",
    "Martial Arts" to "martial-arts",
    "Mecha" to "mecha",
    "Medical" to "medical",
    "Military" to "military",
    "Mystery" to "mystery",
    "Mythology" to "mythology",
    "Organized Crime" to "organized-crime",
    "Parody" to "parody",
    "Psychological" to "psychological",
    "Reincarnation" to "reincarnation",
    "Romance" to "romance",
    "Samurai" to "samurai",
    "School" to "school",
    "Sci-Fi" to "sci-fi",
    "Sci-Fi & Fantasy" to "sci-fi-fantasy",
    "Science Fiction" to "science-fiction",
    "Seinen" to "seinen",
    "Shounen" to "shounen",
    "Showbiz" to "showbiz",
    "Slice of Life" to "slice-of-life",
    "Space" to "space",
    "Sports" to "sports",
    "Strategy Game" to "strategy-game",
    "Super Power" to "super-power",
    "Supernatural" to "supernatural",
    "Survival" to "survival",
    "Suspense" to "suspense",
    "Team Sports" to "team-sports",
    "Thriller" to "thriller",
    "Time Travel" to "time-travel",
    "TV Movie" to "tv-movie",
    "Urban Fantasy" to "urban-fantasy",
    "Video Game" to "video-game",
    "Villainess" to "villainess",
    "Visual Arts" to "visual-arts",
    "War" to "war",
    "Western" to "western",
)
