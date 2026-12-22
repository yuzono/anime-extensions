package eu.kanade.tachiyomi.animeextension.es.hackstore

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La busqueda por texto ignora el filtro"),
    GenreFilter(),
)

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class GenreFilter :
    UriPartFilter(
        "Tipos",
        arrayOf(
            Pair("<Seleccionar>", ""),
            Pair("Películas", "peliculas"),
            Pair("Series", "series"),
            Pair("Animes", "animes"),
            Pair("Acción", "genero/accion"),
            Pair("Action & Adventure", "genero/action-adventure"),
            Pair("Animación", "genero/animacion"),
            Pair("Aventura", "genero/aventura"),
            Pair("Bélica", "genero/belica"),
            Pair("Ciencia ficción", "genero/ciencia-ficcion"),
            Pair("Comedia", "genero/comedia"),
            Pair("Crimen", "genero/crimen"),
            Pair("Documental", "genero/documental"),
            Pair("Drama", "genero/drama"),
            Pair("Familia", "genero/familia"),
            Pair("Fantasía", "genero/fantasia"),
            Pair("Historia", "genero/historia"),
            Pair("Kids", "genero/kids"),
            Pair("Misterio", "genero/misterio"),
            Pair("Música", "genero/musica"),
            Pair("Occidental", "genero/occidental"),
            Pair("Película de TV", "genero/pelicula-de-tv"),
            Pair("Reality", "genero/reality"),
            Pair("Romance", "genero/romance"),
            Pair("Sci-Fi & Fantasy", "genero/sci-fi-fantasy"),
            Pair("Soap", "genero/soap"),
            Pair("Suspense", "genero/suspense"),
            Pair("Suspenso", "genero/suspenso"),
            Pair("Terror", "genero/terror"),
            Pair("War & Politics", "genero/war-politics"),
            Pair("Western", "genero/western"),
        ),
    )
