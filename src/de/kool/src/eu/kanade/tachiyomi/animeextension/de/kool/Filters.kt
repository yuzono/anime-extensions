package eu.kanade.tachiyomi.animeextension.de.kool

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

enum class Catalog { MOVIE, SERIES, LIVE }

open class SelectFilter(name: String, private val options: List<Pair<String, String>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class CatalogFilter :
    SelectFilter(
        "Katalog",
        listOf("Filme" to "movie", "Serien" to "series", "Live-TV" to "live"),
    ) {
    val catalog get() = Catalog.entries[state]
}

class SortFilter :
    SelectFilter(
        "Sortierung",
        listOf(
            "Beliebt" to "popularity",
            "Angesagt heute" to "trendingDay",
            "Angesagt diese Woche" to "trendingWeek",
            "Neueste (nur Filme)" to "releaseDate",
            "A–Z (nur Live-TV)" to "name",
        ),
    ) {
    fun valueFor(catalog: Catalog): String = when (catalog) {
        Catalog.MOVIE -> value.takeUnless { it == "name" } ?: "popularity"
        Catalog.SERIES -> value.takeUnless { it == "name" || it == "releaseDate" } ?: "popularity"
        Catalog.LIVE -> if (value == "name") "name" else "trending"
    }
}

class GenreCheckBox(name: String, val id: String) : AnimeFilter.CheckBox(name)

open class GenreFilter(name: String, genres: List<Pair<String, String>>) : AnimeFilter.Group<GenreCheckBox>(name, genres.map { GenreCheckBox(it.first, it.second) }) {
    val selected get() = state.filter { it.state }.map { it.id }
}

class YearFilter :
    SelectFilter(
        "Jahr",
        listOf("Alle" to "") + (Calendar.getInstance().get(Calendar.YEAR) downTo 1900).map { it.toString() to it.toString() },
    )

class OriginalLanguageFilter :
    SelectFilter(
        "Originalsprache",
        listOf(
            "Alle" to "",
            "Deutsch" to "de",
            "Englisch" to "en",
            "Japanisch" to "ja",
            "Koreanisch" to "ko",
            "Chinesisch" to "zh",
            "Französisch" to "fr",
            "Spanisch" to "es",
            "Italienisch" to "it",
            "Türkisch" to "tr",
            "Hindi" to "hi",
        ),
    )

class CountryFilter :
    SelectFilter(
        "Land (nur Live-TV)",
        listOf("Alle" to "") + listOf(
            "Albania", "Arabia", "Balkans", "Bulgaria", "Croatia", "France", "France Sport", "Germany", "Italy",
            "Netherlands", "Poland", "Portugal", "Romania", "Russia", "Spain", "Turkey", "United Kingdom",
        ).map { it to it },
    )

private val MOVIE_GENRES = listOf(
    "Action" to "28",
    "Abenteuer" to "12",
    "Animation" to "16",
    "Komödie" to "35",
    "Krimi" to "80",
    "Dokumentarfilm" to "99",
    "Drama" to "18",
    "Familie" to "10751",
    "Fantasy" to "14",
    "Historie" to "36",
    "Horror" to "27",
    "Musik" to "10402",
    "Mystery" to "9648",
    "Liebesfilm" to "10749",
    "Science Fiction" to "878",
    "TV-Film" to "10770",
    "Thriller" to "53",
    "Kriegsfilm" to "10752",
    "Western" to "37",
)

private val SERIES_GENRES = listOf(
    "Action & Adventure" to "10759",
    "Animation" to "16",
    "Komödie" to "35",
    "Krimi" to "80",
    "Dokumentarfilm" to "99",
    "Drama" to "18",
    "Familie" to "10751",
    "Kids" to "10762",
    "Mystery" to "9648",
    "News" to "10763",
    "Reality" to "10764",
    "Sci-Fi & Fantasy" to "10765",
    "Soap" to "10766",
    "Talk" to "10767",
    "War & Politics" to "10768",
    "Western" to "37",
)

class MovieGenreFilter : GenreFilter("Genres (Filme)", MOVIE_GENRES)

class SeriesGenreFilter : GenreFilter("Genres (Serien)", SERIES_GENRES)

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Die Suche ignoriert alle Filter außer dem Katalog."),
    CatalogFilter(),
    SortFilter(),
    AnimeFilter.Separator(),
    MovieGenreFilter(),
    SeriesGenreFilter(),
    YearFilter(),
    OriginalLanguageFilter(),
    AnimeFilter.Separator(),
    CountryFilter(),
)
