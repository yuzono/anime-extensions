package eu.kanade.tachiyomi.animeextension.de.filmpalast

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class CategoryFilter :
    UriPartFilter(
        "Kategorie",
        arrayOf(
            "Neueste" to "",
            "Neue Filme" to "movies/new",
            "Top Filme" to "movies/top",
            "Serien" to "serien/view",
        ),
    )

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf("Alle" to "") + GENRES.map { it to it },
    )

class MovieLetterFilter :
    UriPartFilter(
        "Filme A-Z",
        arrayOf("Alle" to "") + LETTERS.map { it to it },
    )

class SeriesLetterFilter :
    UriPartFilter(
        "Serien A-Z",
        arrayOf("Alle" to "") + LETTERS.map { it to it },
    )

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Die Textsuche ignoriert die Filter."),
    AnimeFilter.Header("Es gilt nur ein Filter: Genre, dann A-Z, dann Kategorie."),
    GenreFilter(),
    MovieLetterFilter(),
    SeriesLetterFilter(),
    CategoryFilter(),
)

/** Path segments of the listing the filters select, without the page number. */
fun AnimeFilterList.toPathSegments(): List<String> {
    filterNotEmpty<GenreFilter>()?.let { return listOf("search", "genre", it) }
    filterNotEmpty<MovieLetterFilter>()?.let { return listOf("search", "alpha", it) }
    filterNotEmpty<SeriesLetterFilter>()?.let { return listOf("search", "serien", "alpha", it) }
    val category = firstInstanceOrNull<CategoryFilter>()?.toUriPart().orEmpty()
    return category.split("/").filter(String::isNotEmpty) + "page"
}

private inline fun <reified T : UriPartFilter> AnimeFilterList.filterNotEmpty(): String? = firstInstanceOrNull<T>()?.toUriPart()?.takeIf(String::isNotEmpty)

private val LETTERS = listOf("0-9") + ('A'..'Z').map(Char::toString)

private val GENRES = listOf(
    "Abenteuer",
    "Action",
    "Animation",
    "Biographie",
    "Dokumentation",
    "Drama",
    "Englisch",
    "Familie",
    "Fantasy",
    "Geschichte",
    "Horror",
    "Komödie",
    "Krieg",
    "Krimi",
    "Musik",
    "Mystery",
    "Romantik",
    "Sci-Fi",
    "Sport",
    "Thriller",
    "Western",
    "Zeichentrick",
)
