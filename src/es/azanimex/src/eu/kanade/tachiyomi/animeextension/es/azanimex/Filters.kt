package eu.kanade.tachiyomi.animeextension.es.azanimex

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class TaxonomyFilter(
    displayName: String,
    val param: String,
    private val options: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val selected get() = options[state].second
}

class GenreFilter : TaxonomyFilter("Género", "genero", GENRES)

class TypeFilter : TaxonomyFilter("Tipo", "tipo", TYPES)

class VersionFilter : TaxonomyFilter("Versión", "version", VERSIONS)

fun getFilters() = AnimeFilterList(
    GenreFilter(),
    TypeFilter(),
    VersionFilter(),
)

private const val ALL = "Todos"

private val GENRES = arrayOf(
    ALL to "",
    "Acción" to "accion",
    "Artes Marciales" to "artes-marciales",
    "Aventura" to "aventura",
    "Boys Love" to "boys-love",
    "Ciencia Ficción" to "ciencia-ficcion",
    "Coches" to "coches",
    "Comedia" to "comedia",
    "Demonios" to "demonios",
    "Deportes" to "deportes",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Escolar" to "escolar",
    "Espacial" to "espacial",
    "Experimental" to "experimental",
    "Fantasía" to "fantasia",
    "Girls Love" to "girls-love",
    "Gore" to "gore",
    "Harem" to "harem",
    "Histórico" to "historico",
    "Horror" to "horror",
    "Infantil" to "infantil",
    "Josei" to "josei",
    "Juego" to "juego",
    "Magia" to "magia",
    "Mecha" to "mecha",
    "Militar" to "militar",
    "Misterio" to "misterio",
    "Música" to "musica",
    "Parodia" to "parodia",
    "Policial" to "policial",
    "Psicológico" to "psicologico",
    "Recuentos de la vida" to "recuentos-de-la-vida",
    "Romance" to "romance",
    "Samurái" to "samurai",
    "Seinen" to "seinen",
    "Shoujo" to "shoujo",
    "Shounen" to "shounen",
    "Sobrenatural" to "sobrenatural",
    "Superpoderes" to "superpoderes",
    "Supervivencia" to "supervivencia",
    "Suspenso" to "suspenso",
    "Vampiros" to "vampiros",
    "Viaje en el tiempo" to "viaje-en-el-tiempo",
)

private val TYPES = arrayOf(
    ALL to "",
    "Serie" to "serie",
    "Película" to "pelicula",
    "OVA" to "ova",
    "ONA" to "ona",
    "Especial" to "especial",
    "Música" to "musica",
)

private val VERSIONS = arrayOf(
    ALL to "",
    "BD" to "bd",
    "DVD" to "dvd",
    "TV" to "tv",
    "WEB" to "web",
)
