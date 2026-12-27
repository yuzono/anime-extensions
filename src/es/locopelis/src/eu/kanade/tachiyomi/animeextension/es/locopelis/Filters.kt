package eu.kanade.tachiyomi.animeextension.es.locopelis

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getLocoPelisFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
    GenreFilter(),
)

class GenreFilter : AnimeFilter.Select<String>("Géneros", GENRES.map { it.first }.toTypedArray()) {
    fun toUriPart() = GENRES[state].second
}

private val GENRES = listOf(
    "<Seleccionar>" to "",
    "Últ. agregadas" to "pelicula/ultimas-peliculas",
    "Más votadas" to "pelicula/peliculas-mas-votadas",
    "Más visitadas" to "pelicula/peliculas-mas-vistas",
    "Acción" to "categoria/accion/",
    "Animación e Infantil" to "categoria/animacion-e-infantil/",
    "Anime" to "categoria/anime/",
    "Artes Marciales" to "categoria/artes-marciales/",
    "Aventura" to "categoria/aventura/",
    "Bélico (Guerra)" to "categoria/belico/",
    "Ciencia Ficción" to "categoria/ciencia-ficcion/",
    "Comedia" to "categoria/comedia/",
    "Deporte" to "categoria/deporte/",
    "Documentales" to "categoria/documentales/",
    "Drama" to "categoria/drama/",
    "Eróticas +18" to "categoria/eroticas/",
    "Fantasía" to "categoria/fantasia/",
    "Intriga" to "categoria/intriga/",
    "Musical" to "categoria/musical/",
    "Religiosas" to "categoria/religiosas/",
    "Romance" to "categoria/romance/",
    "Suspenso" to "categoria/suspenso/",
    "Terror" to "categoria/terror/",
    "Western" to "categoria/western/",
)
