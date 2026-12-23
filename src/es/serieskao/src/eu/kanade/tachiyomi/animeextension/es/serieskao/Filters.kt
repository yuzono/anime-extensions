package eu.kanade.tachiyomi.animeextension.es.serieskao

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull
import java.util.Calendar

fun getSeriesKaoFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
    AnimeFilter.Header("Solo se aplica uno: género, año o sección, en ese orden"),
    GenreFilter(),
    YearFilter(),
    SectionFilter(),
)

/** The site can't combine filters, so the first one set wins. */
fun AnimeFilterList.toPath(): String? = firstInstanceOrNull<GenreFilter>()?.toPath()
    ?: firstInstanceOrNull<YearFilter>()?.toPath()
    ?: firstInstanceOrNull<SectionFilter>()?.toPath()

open class PathFilter(name: String, private val options: List<Pair<String, String?>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    fun toPath(): String? = options[state].second
}

class SectionFilter : PathFilter("Sección", SECTIONS)

class GenreFilter : PathFilter("Género", listOf(UNSET) + GENRES.map { (name, slug) -> name to "generos/$slug" })

class YearFilter :
    PathFilter(
        "Año",
        // Titles announced for next year are already listed.
        listOf(UNSET) + (Calendar.getInstance().get(Calendar.YEAR) + 1 downTo OLDEST_YEAR).map { it.toString() to "year/$it" },
    )

private const val OLDEST_YEAR = 1929

private val UNSET = "<Seleccionar>" to null

// The first one is the same list as Popular.
private val SECTIONS = listOf(
    "Series populares" to "series/populares",
    "Series" to "series",
    "Películas populares" to "peliculas/populares",
    "Películas" to "peliculas",
    "Animes populares" to "animes/populares",
    "Animes" to "animes",
    "Doramas" to "generos/dorama",
)

private val GENRES = listOf(
    "Acción" to "accion",
    "Acción y aventura" to "action-adventure",
    "Animación" to "animacion",
    "Aventura" to "aventura",
    "Bélica" to "belica",
    "Ciencia ficción" to "ciencia-ficcion",
    "Ciencia ficción y fantasía" to "sci-fi-fantasy",
    "Comedia" to "comedia",
    "Crimen" to "crimen",
    "Documental" to "documental",
    "Drama" to "drama",
    "Familia" to "familia",
    "Fantasía" to "fantasia",
    "Guerra" to "guerra",
    "Guerra y política" to "war-politics",
    "Historia" to "historia",
    "Infantil" to "kids",
    "Misterio" to "misterio",
    "Música" to "musica",
    "Película de TV" to "pelicula-de-tv",
    "Reality" to "reality",
    "Romance" to "romance",
    "Suspense" to "suspense",
    "Telenovela" to "soap",
    "Terror" to "terror",
    "Western" to "western",
)
