package eu.kanade.tachiyomi.animeextension.es.beatzanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class UriPartFilter(
    name: String,
    val param: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
    fun getValue(): String = vals[state].second
}

class SourceFilter :
    UriPartFilter(
        "Fuente",
        "fuente",
        arrayOf(
            Pair("Todos", ""),
            Pair("BDRip", "BDRip"),
            Pair("WebRip", "WebRip"),
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Estado",
        "estado",
        arrayOf(
            Pair("Todos", ""),
            Pair("En Emisión", "En Emision"),
            Pair("Finalizado", "Finalizado"),
        ),
    )

class TypeFilter :
    UriPartFilter(
        "Tipo",
        "tipo-anime",
        arrayOf(
            Pair("Todos", ""),
            Pair("Serie", "Serie"),
            Pair("Película", "Pelicula"),
        ),
    )

class GenreCheckBox(name: String) : AnimeFilter.CheckBox(name)

class GenreFilter :
    AnimeFilter.Group<GenreCheckBox>(
        "Géneros",
        GENRES.map(::GenreCheckBox),
    )

private val GENRES = listOf(
    "Acción",
    "Aventura",
    "Ciencia ficción",
    "Comedia",
    "Demonios",
    "Deportes",
    "Drama",
    "Ecchi",
    "Escolar",
    "Fantasía",
    "Gore",
    "Harem",
    "Historico",
    "Horror",
    "Isekai",
    "Juego",
    "Mágico",
    "Mecha",
    "Militar",
    "Misterio",
    "Mitología",
    "Música",
    "Parodia",
    "Policial",
    "Psicológico",
    "Recuentos de la vida",
    "Romance",
    "Sci-Fi",
    "Seinen",
    "Shoujo",
    "Shounen",
    "Sobrenatural",
    "Supernatural",
    "Superpoder",
    "Thriller",
    "Vampiro",
)
