package eu.kanade.tachiyomi.animeextension.de.moflixstream

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    UriPartFilter(
        "Typ",
        arrayOf(
            "Filme" to "movies",
            "Serien" to "series",
        ),
    )

class SortFilter :
    UriPartFilter(
        "Sortieren nach",
        arrayOf(
            "Beliebtheit" to "popularity:desc",
            "Bewertung" to "rating:desc",
            "Neu hinzugefügt" to "created_at:desc",
            "Erscheinungsdatum" to "release_date:desc",
        ),
    )

fun moflixFilters() = AnimeFilterList(
    AnimeFilter.Header("Filter werden bei einer Textsuche ignoriert"),
    TypeFilter(),
    SortFilter(),
)
