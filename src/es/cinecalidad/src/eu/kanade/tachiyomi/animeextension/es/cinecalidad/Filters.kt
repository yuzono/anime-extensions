package eu.kanade.tachiyomi.animeextension.es.cinecalidad

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

internal fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
    CategoryFilter(),
)

internal class CategoryFilter :
    AnimeFilter.Select<String>(
        "Categoría",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
    val category get() = CATEGORIES[state].second
}

internal sealed interface Category {
    /** A paginated listing below the base url. */
    class Listing(val path: String) : Category

    /** This year's releases. */
    object Releases : Category

    /** The featured widget of the home page, which has no pages. */
    object Featured : Category
}

private val CATEGORIES = listOf(
    "<Seleccionar>" to null,
    "Series" to Category.Listing("ver-serie"),
    "Estrenos" to Category.Releases,
    "Destacadas" to Category.Featured,
    "Acción" to genre("accion"),
    "Acción y Aventura" to genre("action-adventure"),
    "Animación" to genre("animacion"),
    "Aventura" to genre("aventura"),
    "Bélico" to genre("belica"),
    "Ciencia ficción" to genre("ciencia-ficcion"),
    "Sci-Fi & Fantasy" to genre("sci-fi-fantasy"),
    "Comedia" to genre("comedia"),
    "Crimen" to genre("crimen"),
    "Documental" to genre("documental"),
    "Drama" to genre("drama"),
    "Familia" to genre("familia"),
    "Fantasía" to genre("fantasia"),
    "Historia" to genre("historia"),
    "Misterio" to genre("misterio"),
    "Música" to genre("musica"),
    "Romance" to genre("romance"),
    "Suspenso" to genre("suspense"),
    "Terror" to genre("terror"),
)

private fun genre(slug: String) = Category.Listing("genero-de-la-pelicula/$slug")
