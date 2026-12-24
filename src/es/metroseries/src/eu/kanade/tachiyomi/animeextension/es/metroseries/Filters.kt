package eu.kanade.tachiyomi.animeextension.es.metroseries

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
    TypeFilter(),
    GenreFilter(),
)

enum class Type(val label: String, val path: String, val value: String) {
    SERIES("Series", "cartelera-series", "series"),
    MOVIES("Películas", "cartelera-peliculas", "movies"),
}

class TypeFilter : AnimeFilter.Select<String>("Tipo", Type.entries.map { it.label }.toTypedArray()) {
    val selected: Type get() = Type.entries[state]
}

class GenreFilter : AnimeFilter.Select<String>("Género", GENRES.map { it.first }.toTypedArray()) {
    /** Empty while no genre is selected. */
    val selected: String get() = GENRES[state].second
}

// The site has some genres in both Spanish and English, with different titles in each
private val GENRES = listOf(
    "Todos" to "",
    "Acción" to "accion",
    "Action" to "action",
    "Action & Adventure" to "action-adventure",
    "Animación" to "animacion",
    "Animation" to "animation",
    "Aventura" to "aventura",
    "Bélica" to "belica",
    "Biografía" to "biografia",
    "Ciencia ficción" to "ciencia-ficcion",
    "Comedia" to "comedia",
    "Comedia (s)" to "comedia-s",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Crimen" to "crimen",
    "Deporte" to "deporte",
    "Documental" to "documental",
    "Drama" to "drama",
    "Familia" to "familia",
    "Family" to "family",
    "Fantasía" to "fantasia",
    "Fantasy" to "fantasy",
    "Guerra" to "guerra",
    "Historia" to "historia",
    "History" to "history",
    "Kids" to "kids",
    "Misterio" to "misterio",
    "Música" to "musica",
    "Mystery" to "mystery",
    "Niños" to "ninos",
    "Reality" to "reality",
    "Romance" to "romance",
    "Sci-Fi & Fantasy" to "sci-fi-fantasy",
    "Science Fiction" to "science-fiction",
    "Soap" to "soap",
    "Supervivencia" to "supervivencia",
    "Suspense" to "suspense",
    "Talk" to "talk",
    "Telenovela" to "telenovela",
    "Terror" to "terror",
    "Thriller" to "thriller",
    "War" to "war",
    "War & Politics" to "war-politics",
    "Western" to "western",
)
