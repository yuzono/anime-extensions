package eu.kanade.tachiyomi.animeextension.es.pelisforte

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

fun getPelisForteFilters() = AnimeFilterList(
    GenreFilter(),
    LanguageFilter(),
    YearFilter(),
    AnimeFilter.Separator(),
    AnimeFilter.Header("Ignora la búsqueda y los demás filtros"),
    SeriesFilter(),
)

class SeriesFilter : AnimeFilter.CheckBox("Solo series")

/** A filter whose [value] goes in the search url as [queryName]. */
abstract class QueryFilter(
    name: String,
    val queryName: String,
    private val options: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class GenreFilter : QueryFilter("Género", "category_name", GENRES)

class LanguageFilter : QueryFilter("Idioma", "idiomas", LANGUAGES)

class YearFilter : QueryFilter("Año", "annee", getYears())

private val ANY = "Todos" to ""

private const val OLDEST_YEAR = 1938

private fun getYears() = listOf(ANY) +
    (Calendar.getInstance().get(Calendar.YEAR) downTo OLDEST_YEAR).map { "$it" to "$it" }

private val LANGUAGES = listOf(
    ANY,
    "Español Latino" to "espanol-latino",
    "Castellano" to "castellano",
    "Subtitulado" to "subtituladas-p02",
)

private val GENRES = listOf(
    ANY,
    "Acción" to "accion-p01",
    "Animación" to "animacion-p04",
    "Aventura" to "aventura",
    "Bélicas" to "belica",
    "Ciencia ficción" to "ciencia-ficcion",
    "Comedia" to "comedia",
    "Crimen" to "crimen",
    "Documentales" to "documental",
    "Drama" to "drama",
    "Familia" to "familia-p01",
    "Fantasía" to "fantasia-p01",
    "Historia" to "historia",
    "Horror" to "horror",
    "Misterio" to "misterio",
    "Música" to "musica",
    "Navidad" to "navidad",
    "Película de TV" to "pelicula-de-tv",
    "Romance" to "romance",
    "Suspenso" to "suspense",
    "Terror" to "terror-p01",
    "Western" to "western",
)
