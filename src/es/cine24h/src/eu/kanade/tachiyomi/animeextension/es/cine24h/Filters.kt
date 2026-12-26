package eu.kanade.tachiyomi.animeextension.es.cine24h

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import java.util.Calendar

class HeaderFilter(name: String) : AnimeFilter.Header(name)

open class UriPartFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    /** The listing path, or null while the first ("any") entry is selected. */
    val selected: String? get() = options[state].second.ifEmpty { null }
}

class TypeFilter :
    UriPartFilter(
        "Tipo",
        arrayOf(
            "<Seleccionar>" to "",
            "Estrenos" to "estrenos",
            "Películas" to "peliculas",
            "Series" to "series",
        ),
    )

class GenreFilter :
    UriPartFilter(
        "Género",
        arrayOf(
            "<Seleccionar>" to "",
            "Acción" to "category/accion",
            "Action & Adventure" to "category/action-adventure",
            "Animación" to "category/animacion",
            "Aventura" to "category/aventura",
            "Bélica" to "category/belica",
            "Ciencia ficción" to "category/ciencia-ficcion",
            "Comedia" to "category/comedia",
            "Comedia romántica" to "category/comedia-romantica",
            "Crimen" to "category/crimen",
            "Documental" to "category/documental",
            "Drama" to "category/drama",
            "Familia" to "category/familia",
            "Fantasía" to "category/fantasia",
            "Foreign" to "category/foreign",
            "Guerra" to "category/guerra",
            "Historia" to "category/historia",
            "Kids" to "category/kids",
            "Misterio" to "category/misterio",
            "Música" to "category/musica",
            "Navidad" to "category/navidad",
            "Película de TV" to "category/pelicula-de-tv",
            "Película de la televisión" to "category/pelicula-de-la-television",
            "Reality" to "category/reality",
            "Religión" to "category/religion",
            "Romance" to "category/romance",
            "Sci-Fi & Fantasy" to "category/sci-fi-fantasy",
            "Soap" to "category/soap",
            "Suspenso" to "category/suspense",
            "Terror" to "category/terror",
            "War & Politics" to "category/war-politics",
            "Western" to "category/western",
        ),
    )

class YearFilter :
    UriPartFilter(
        "Año",
        arrayOf("<Seleccionar>" to "") + (Calendar.getInstance().get(Calendar.YEAR) downTo 1950)
            .map { it.toString() to "release/$it" },
    )
