package eu.kanade.tachiyomi.animeextension.es.mhdflix

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

open class OptionFilter(
    name: String,
    private val options: List<Pair<String, String?>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class CategoryFilter :
    OptionFilter(
        "Categoría",
        listOf(ALL, "Anime" to "Anime", "Doramas" to "dorama"),
    )

class TypeFilter :
    OptionFilter(
        "Tipo",
        listOf(ALL, "Series" to TYPE_SERIES, "Películas" to TYPE_MOVIE),
    )

class GenreFilter : OptionFilter("Género", listOf(ALL) + GENRES.map { it to it })

class YearFilter :
    OptionFilter(
        "Año",
        listOf(ALL) + (Calendar.getInstance().get(Calendar.YEAR) + 1 downTo FIRST_YEAR).map { "$it" to "$it" },
    )

class SortFilter :
    OptionFilter(
        "Ordenar por",
        listOf("Más populares" to SORT_POPULAR, "Añadidos recientemente" to null),
    )

fun getFilters() = AnimeFilterList(
    CategoryFilter(),
    TypeFilter(),
    GenreFilter(),
    YearFilter(),
    AnimeFilter.Separator(),
    AnimeFilter.Header("La búsqueda por texto ignora el orden, y también la categoría si eliges un género"),
    SortFilter(),
)

const val SORT_POPULAR = "most_favorited"

private const val FIRST_YEAR = 1936

private val ALL = "Todos" to null

private val GENRES = listOf(
    "Acción",
    "Action",
    "Adventure",
    "Animación",
    "Animation",
    "Anime-LAT",
    "Aventura",
    "Bélica",
    "Ciencia ficción",
    "Comedia",
    "Comedy",
    "Crime",
    "Crimen",
    "Documental",
    "Drama",
    "Echii",
    "Familia",
    "Family",
    "Fantasía",
    "Fantasy",
    "Hentai",
    "Historia",
    "Horror",
    "Kids",
    "Misterio",
    "Música",
    "Mystery",
    "Novela",
    "Película de TV",
    "Politics",
    "Reality",
    "Romance",
    "Sci-Fi",
    "Science Fiction",
    "Soap",
    "Suspense",
    "Terror",
    "Thriller",
    "War",
    "Western",
)
