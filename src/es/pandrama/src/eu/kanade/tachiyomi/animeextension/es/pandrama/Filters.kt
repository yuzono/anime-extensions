package eu.kanade.tachiyomi.animeextension.es.pandrama

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getPandramaFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
    QueryFilter("Ordenar por", "sort", SORTS),
    QueryFilter("Género", "genre", GENRES),
    QueryFilter("País", "country", COUNTRIES),
    QueryFilter("Año", "year", YEARS),
    QueryFilter("Estado", "status", STATUSES),
    QueryFilter("Idioma", "lang", LANGUAGES),
)

class QueryFilter(
    name: String,
    val param: String,
    private val options: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

private val SORTS = arrayOf(
    "Populares" to "popular",
    "Recientes" to "",
    "Actualizado" to "updated",
    "Mejor valorados" to "rating",
    "A–Z" to "title",
)

private val GENRES = arrayOf(
    "Todo" to "",
    "Drama" to "drama",
    "Romance" to "romance",
    "Comedia" to "comedia",
    "Sci-Fi & Fantasy" to "sci-fi-fantasy",
    "Boys Love" to "boys-love",
    "Misterio" to "misterio",
    "Action & Adventure" to "action-adventure",
    "Crimen" to "crimen",
    "Animación" to "animacion",
    "Fantasía" to "fantasia",
    "Familia" to "familia",
    "War & Politics" to "war-politics",
    "Girls Love" to "girls-love",
    "Histórico" to "historico",
    "Deporte" to "deporte",
    "Escolar" to "escolar",
    "Sobrenatural" to "sobrenatural",
    "Terror" to "terror",
    "Acción" to "accion",
    "Vida" to "vida",
    "Melodrama" to "melodrama",
    "Soap" to "soap",
    "Erótico" to "erotico",
    "Música" to "musica",
    "Fantasy" to "fantasy",
    "Suspense" to "suspense",
    "Drama IA" to "drama-ia",
    "Suspenso" to "suspenso",
    "Xianxia" to "xianxia",
    "Crime" to "crime",
    "Legal" to "legal",
    "Medicina" to "medicina",
)

private val COUNTRIES = arrayOf(
    "Todo" to "",
    "Canada" to "Canada",
    "China" to "China",
    "Corea del Sur" to "Corea del Sur",
    "Corea el Sur" to "Corea el Sur",
    "EE.UU" to "EE.UU",
    "Estados Unidos" to "United States",
    "Filipinas" to "Filipinas",
    "Hong Kong" to "Hong Kong",
    "Japón" to "Japan",
    "Singapore" to "Singapore",
    "Tailandia" to "Tailandia",
    "Taiwán" to "Taiwan",
)

private val YEARS = arrayOf(
    "Todo" to "",
    "2026" to "2026",
    "2025" to "2025",
    "2024" to "2024",
    "2023" to "2023",
    "2022" to "2022",
    "2021" to "2021",
    "2020" to "2020",
    "2019" to "2019",
    "2018" to "2018",
    "2017" to "2017",
    "2016" to "2016",
    "2015" to "2015",
    "2014" to "2014",
    "2013" to "2013",
    "2012" to "2012",
    "2010" to "2010",
    "2009" to "2009",
    "2007" to "2007",
    "2006" to "2006",
    "2005" to "2005",
    "2003" to "2003",
    "2002" to "2002",
    "2000" to "2000",
)

private val STATUSES = arrayOf(
    "Todo" to "",
    "En emisión" to "on_air",
    "Finalizada" to "finished",
    "Próximamente" to "upcoming",
)

private val LANGUAGES = arrayOf(
    "Todo" to "",
    "Latino" to "mx",
    "Castellano" to "es",
    "Inglés" to "en",
    "Coreano" to "kr",
    "Chino" to "cn",
    "Japonés" to "jp",
    "Tagalo" to "ph",
    "Tailandés" to "td",
)
