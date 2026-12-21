package eu.kanade.tachiyomi.animeextension.es.ennovelas

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getFilters() = AnimeFilterList(
    GenreFilter(),
    YearFilter(),
    CountryFilter(),
)

open class TaxonomyFilter(
    displayName: String,
    private val taxonomy: String,
    private val options: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, arrayOf("Todos", *options.map { it.first }.toTypedArray())) {
    fun toQueryParameter(): Pair<String, String>? = options.getOrNull(state - 1)?.let { taxonomy to it.second }
}

class GenreFilter :
    TaxonomyFilter(
        "Género",
        "genre",
        arrayOf(
            "Drama" to "drama",
            "Romance" to "romance",
            "Acción" to "action",
            "Comedia" to "comedy",
            "Crimen" to "crime",
            "Suspenso" to "thriller",
            "Historia" to "history",
            "Aventura" to "adventure",
            "Misterio" to "mystery",
            "Reality" to "reality-tv",
            "Familia" to "family",
            "Bélico" to "war",
            "Biografía" to "biography",
            "Fantasía" to "fantasy",
            "Musical" to "musical",
            "Terror" to "horror",
        ),
    )

class YearFilter :
    TaxonomyFilter(
        "Año",
        "years",
        (2023 downTo 1981).map { it.toString() to it.toString() }.toTypedArray(),
    )

class CountryFilter :
    TaxonomyFilter(
        "País",
        "country",
        arrayOf(
            "Turquía" to "turkey",
            "México" to "mexico",
            "Colombia" to "colombia",
            "Estados Unidos" to "united-states",
            "Argentina" to "argentina",
            "Brasil" to "brazil",
            "Perú" to "peru",
            "España" to "spain",
            "Venezuela" to "venezuela",
            "Chile" to "chile",
            "Filipinas" to "philippines",
            "India" to "india",
        ),
    )
