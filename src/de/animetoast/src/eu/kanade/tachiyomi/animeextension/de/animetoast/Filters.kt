package eu.kanade.tachiyomi.animeextension.de.animetoast

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second.ifEmpty { null }
}

class CategoryFilter :
    UriPartFilter(
        "Kategorie",
        arrayOf(
            "Alle" to "",
            "Airing" to "airing",
            "Ger Sub" to "ger-sub",
            "Ger Dub" to "ger-dub",
            "Serie (Ger Sub)" to "serie-ger-sub",
            "Serie (Ger Dub)" to "serie",
            "Movie (Ger Sub)" to "movie-ger-sub",
            "Movie (Ger Dub)" to "movie",
            "OVA (Ger Sub)" to "ova-ger-sub",
            "OVA (Ger Dub)" to "ova",
            "Dub Update" to "dub-update",
        ),
    )

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            "Alle" to "",
            "Abenteuer" to "abenteuer",
            "Action" to "action",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Cyberpunk" to "cyberpunk",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Fantasy" to "fantasy",
            "Harem" to "harem",
            "Historical" to "historical",
            "Horror" to "horror",
            "Josei" to "josei",
            "Krimi" to "krimi",
            "Magic" to "magic",
            "Martial-Art" to "martial-art",
            "Mecha" to "mecha",
            "Military" to "military",
            "Musik" to "musik",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Romance" to "romance",
            "School" to "school",
            "SciFi" to "scifi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shoujo-Ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Shounen-Ai" to "shounen-ai",
            "Slice of Life" to "slice-of-life",
            "Splatter" to "splatter",
            "Sport" to "sport",
            "Steampunk" to "steampunk",
            "Superpower" to "superpower",
            "Supernatural" to "supernatural",
            "Violence" to "violence",
        ),
    )

fun getAnimeToastFilters() = AnimeFilterList(
    AnimeFilter.Header("Filter werden mit der Suche kombiniert"),
    CategoryFilter(),
    GenreFilter(),
)
