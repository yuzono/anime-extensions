package eu.kanade.tachiyomi.animeextension.es.latanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull
import java.util.Calendar

object Filters {
    val FILTER_LIST: AnimeFilterList
        get() = AnimeFilterList(
            AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
            YearFilter(),
            GenreFilter(),
            LetterFilter(),
            CategoryFilter(),
        )

    fun getQueryParameters(filters: AnimeFilterList): List<Pair<String, String>> = listOf(
        "fecha" to (filters.firstInstanceOrNull<YearFilter>()?.toUriPart() ?: UNSET),
        "genero" to (filters.firstInstanceOrNull<GenreFilter>()?.toUriPart() ?: UNSET),
        "letra" to (filters.firstInstanceOrNull<LetterFilter>()?.toUriPart() ?: UNSET),
        "categoria" to (filters.firstInstanceOrNull<CategoryFilter>()?.toUriPart() ?: UNSET),
    )

    private const val UNSET = "false"

    private class YearFilter : UriPartFilter("Año", yearValues())

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                "Seleccionar" to UNSET,
                "Acción" to "accion",
                "Aventura" to "aventura",
                "Carreras" to "carreras",
                "Ciencia Ficción" to "ciencia-ficcion",
                "Comedia" to "comedia",
                "Cyberpunk" to "cyberpunk",
                "Deportes" to "deportes",
                "Drama" to "drama",
                "Ecchi" to "ecchi",
                "Escolares" to "escolares",
                "Fantasía" to "fantasia",
                "Gore" to "gore",
                "Harem" to "harem",
                "Horror" to "horror",
                "Josei" to "josei",
                "Lucha" to "lucha",
                "Magia" to "magia",
                "Mecha" to "mecha",
                "Militar" to "militar",
                "Misterio" to "misterio",
                "Música" to "musica",
                "Parodias" to "parodias",
                "Psicológico" to "psicologico",
                "Recuerdos de la vida" to "recuerdos-de-la-vida",
                "Seinen" to "seinen",
                "Shojo" to "shojo",
                "Shonen" to "shonen",
                "Sobrenatural" to "sobrenatural",
                "Vampiros" to "vampiros",
                "Yaoi" to "yaoi",
                "Yuri" to "yuri",
                "Latino" to "latino",
                "Espacial" to "espacial",
                "Histórico" to "historico",
                "Samurai" to "samurai",
                "Artes Marciales" to "artes-marciales",
                "Demonios" to "demonios",
                "Romance" to "romance",
                "Dementia" to "dementia",
                "Policía" to "policia",
                "Castellano" to "castellano",
                "Historia paralela" to "historia-paralela",
                "Aenime" to "aenime",
                "Donghua" to "donghua",
                "Blu-ray" to "blu-ray",
                "Monogatari" to "monogatari",
                "Suspenso" to "suspenso",
                "Isekai" to "isekai",
            ),
        )

    private class LetterFilter :
        UriPartFilter(
            "Letra",
            arrayOf(
                "Seleccionar" to UNSET,
                "0-9" to "09",
                "A" to "A", "B" to "B", "C" to "C", "D" to "D", "E" to "E", "F" to "F",
                "G" to "G", "H" to "H", "I" to "I", "J" to "J", "K" to "K", "L" to "L",
                "M" to "M", "N" to "N", "O" to "O", "P" to "P", "Q" to "Q", "R" to "R",
                "S" to "S", "T" to "T", "U" to "U", "V" to "V", "W" to "W", "X" to "X",
                "Y" to "Y", "Z" to "Z",
            ),
        )

    // Values copied verbatim: some keep capitals, accents and spaces
    private class CategoryFilter :
        UriPartFilter(
            "Categoría",
            arrayOf(
                "Seleccionar" to UNSET,
                "Anime" to "anime",
                "Ova" to "ova",
                "Película" to "Película",
                "Especial" to "especial",
                "Corto" to "corto",
                "Ona" to "ona",
                "Donghua" to "donghua",
                "Sin Censura" to "sin-censura",
                "PREESTRENO" to "preestreno",
                "Pelicula 1080p" to "pelicula-1080p",
                "Latino" to "latino",
                "Pelicula Latino" to "Película Latino",
                "Castellano" to "castellano",
                "Pelicula Castellano" to "Película Castellano",
                "Ova Latino" to "ova-latino",
                "Ova Castellano" to "ova-castellano",
                "Latino Sin Censura" to "latino-sin-censura",
                "Live Action" to "live-action",
                "Cartoon" to "Cartoon",
                "Catalán" to "catalan",
            ),
        )

    private open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun yearValues(): Array<Pair<String, String>> {
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        return buildList {
            add("Seleccionar" to UNSET)
            for (year in currentYear downTo 1982) add(year.toString() to year.toString())
        }.toTypedArray()
    }
}
