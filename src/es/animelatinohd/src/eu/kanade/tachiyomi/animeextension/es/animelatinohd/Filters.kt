package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

open class UriPartFilter(displayName: String, private val vals: List<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class LanguageFilter :
    UriPartFilter(
        "Idioma",
        listOf("Todos" to "", "Latino" to "latinos", "Castellano" to "castellanos"),
    )

class TypeFilter :
    UriPartFilter(
        "Tipo",
        listOf(
            "Todos" to "",
            "Serie" to "TV",
            "Película" to "Movie",
            "Especial" to "Special",
            "Ova" to "OVA",
            "Ona" to "ONA",
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Estado",
        listOf(
            "Todos" to "",
            "Finalizado" to "0",
            "En emisión" to "1",
            "Pausado" to "2",
            "Próximamente" to "3",
        ),
    )

class YearFilter :
    UriPartFilter(
        "Año",
        listOf("Todos" to "") + (Calendar.getInstance().get(Calendar.YEAR) downTo 1970).map { it.toString() to it.toString() },
    )

class GenreFilter : UriPartFilter("Género", listOf("Todos" to "") + GENRES)

fun getAnimeLatinoHDFilters() = AnimeFilterList(
    AnimeFilter.Header("El idioma ignora la búsqueda y los demás filtros"),
    LanguageFilter(),
    AnimeFilter.Separator(),
    TypeFilter(),
    StatusFilter(),
    YearFilter(),
    GenreFilter(),
)

val GENRES = listOf(
    "Acción" to "accion",
    "Artes Marciales" to "artes-marciales",
    "Aventura" to "aventura",
    "Ciencia Ficción" to "ciencia-ficcion",
    "Comedia" to "comedia",
    "Deportes" to "deportes",
    "Detectives" to "detectives",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Escolar" to "escolar",
    "Espacio" to "espacio",
    "Fantasía" to "fantasia",
    "Gore" to "gore",
    "Harem" to "harem",
    "Histórico" to "historico",
    "Horror" to "horror",
    "Isekai" to "isekai",
    "Josei" to "josei",
    "Juegos" to "juegos",
    "Mahou Shoujo" to "mahou-shoujo",
    "Mecha" to "mecha",
    "Militar" to "militar",
    "Misterio" to "misterio",
    "Mitológico" to "mitologico",
    "Música" to "musica",
    "Parodia" to "parodia",
    "Psicológico" to "psicologico",
    "Recuentos de la vida" to "recuentos-de-la-vida",
    "Romance" to "romance",
    "Samuráis" to "samurais",
    "Seinen" to "seinen",
    "Shoujo" to "shoujo",
    "Shoujo Ai" to "shoujo-ai",
    "Shounen" to "shounen",
    "Shounen Ai" to "shounen-ai",
    "Sobrenatural" to "sobrenatural",
    "Soft Hentai" to "soft-hentai",
    "Super Poderes" to "super-poderes",
    "Suspenso" to "suspenso",
    "Vampiros" to "vampiros",
)
