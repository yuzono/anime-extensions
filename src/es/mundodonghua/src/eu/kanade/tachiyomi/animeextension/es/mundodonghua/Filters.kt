package eu.kanade.tachiyomi.animeextension.es.mundodonghua

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

class ListFilter : AnimeFilter.Select<String>("Lista", LISTS.map { it.first }.toTypedArray()) {
    val path get() = LISTS[state].second
}

class GenreFilter : AnimeFilter.Select<String>("Géneros", GENRES) {
    /** The site uses the genre's name in the url. */
    val genre get() = GENRES[state].takeIf { state != 0 }
}

private val LISTS = listOf(
    "Todas" to "lista-donghuas",
    "En emisión" to "lista-donghuas-emision",
    "Finalizadas" to "lista-donghuas-finalizados",
    "Recopiladas" to "lista-donghuas-recopilados",
)

private val GENRES = arrayOf(
    "<Seleccionar>",
    "Acción",
    "Artes Marciales",
    "Aventura",
    "Ciencia Ficción",
    "Comedia",
    "Comida",
    "Cultivación",
    "Demonios",
    "Deportes",
    "Drama",
    "Ecchi",
    "Escolar",
    "Fantasía",
    "Harem",
    "Harem Inverso",
    "Historico",
    "Idols",
    "Juegos",
    "Lucha",
    "Magia",
    "Mechas",
    "Militar",
    "Misterio",
    "Mitología",
    "Música",
    "Parodia",
    "Película",
    "Por Definir",
    "Psicológico",
    "Reencarnación",
    "Romance",
    "Seinen",
    "Shojo",
    "Shonen",
    "Sobrenatural",
    "Sucesos de la Vida",
    "Superpoderes",
    "Suspenso",
    "Terror",
    "Vampiros",
    "Venganza",
    "Viaje a Otro Mundo",
    "Videojuegos",
    "Yaoi",
    "Zombis",
)
