package eu.kanade.tachiyomi.animeextension.es.lacartoons

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

internal fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
    StudioFilter(),
)

internal class StudioFilter : AnimeFilter.Select<String>("Estudio", STUDIOS.map { it.first }.toTypedArray()) {
    val value get() = STUDIOS[state].second
}

private val STUDIOS = listOf(
    "<Seleccionar>" to "",
    "Nickelodeon" to "1",
    "Cartoon Network" to "2",
    "Fox Kids" to "3",
    "Hanna Barbera" to "4",
    "Disney" to "5",
    "Warner Channel" to "6",
    "Marvel" to "7",
    "Otros" to "8",
)
