package eu.kanade.tachiyomi.animeextension.de.animestream

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

class TypeFilter : AnimeFilter.Select<String>("Typ", arrayOf("Serien", "Filme")) {
    val isMovie get() = state == 1
}

class GenreFilter : AnimeFilter.Select<String>("Genre", GENRES) {
    val genre get() = GENRES[state].takeIf { state > 0 }

    companion object {
        private val GENRES = arrayOf(
            "Alle",
            "Abenteuer",
            "Action",
            "Action & Adventure",
            "Animation",
            "fantasy",
            "Komödie",
            "Sci-Fi & Fantasy",
        )
    }
}

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Filter werden bei der Textsuche ignoriert"),
    TypeFilter(),
    GenreFilter(),
)
