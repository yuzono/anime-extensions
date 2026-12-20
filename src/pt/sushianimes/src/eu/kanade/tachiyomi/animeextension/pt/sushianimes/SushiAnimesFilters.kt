package eu.kanade.tachiyomi.animeextension.pt.sushianimes

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object SushiAnimesFilters {

    class CatalogFilter : AnimeFilter.Select<String>("Catálogo", CATALOGS.map { it.first }.toTypedArray()) {
        val value get() = CATALOGS[state].second
    }

    class CategoryFilter : AnimeFilter.Select<String>("Categoria", CATEGORIES.map { it.first }.toTypedArray()) {
        val value get() = CATEGORIES[state].second
    }

    class RatingFilter : AnimeFilter.Select<String>("Nota", RATINGS.map { it.first }.toTypedArray()) {
        val value get() = RATINGS[state].second
    }

    class YearFilter : AnimeFilter.Select<String>("Ano de Lançamento", YEARS.map { it.first }.toTypedArray()) {
        val value get() = YEARS[state].second
    }

    class SortFilter : AnimeFilter.Select<String>("Ordenar por", SORTS.map { it.first }.toTypedArray()) {
        val value get() = SORTS[state].second
    }

    fun getFilterList() = AnimeFilterList(
        CatalogFilter(),
        CategoryFilter(),
        RatingFilter(),
        YearFilter(),
        SortFilter(),
    )

    fun catalogPath(filters: AnimeFilterList): String = filters.filterIsInstance<CatalogFilter>().firstOrNull()?.value ?: "/animes"

    fun toJson(filters: AnimeFilterList): String? {
        var category = ""
        var imdb = ""
        var released = ""
        var sorting = ""

        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> category = filter.value
                is RatingFilter -> imdb = filter.value
                is YearFilter -> released = filter.value
                is SortFilter -> sorting = filter.value
                else -> {}
            }
        }

        if (category.isEmpty() && imdb.isEmpty() && released.isEmpty() && sorting.isEmpty()) {
            return null
        }

        return buildJsonObject {
            if (category.isNotEmpty()) put("category", category)
            if (imdb.isNotEmpty()) put("imdb", imdb)
            if (released.isNotEmpty()) put("released", released)
            if (sorting.isNotEmpty()) put("sorting", sorting)
        }.toString()
    }

    private val CATEGORIES = listOf(
        "Todas" to "",
        "Ação" to "14",
        "Adulto" to "56",
        "Animação" to "7",
        "Artes Marciais" to "58",
        "Aventura" to "8",
        "Comédia" to "9",
        "Crime" to "16",
        "Demônios" to "44",
        "Drama" to "2",
        "Dublado" to "57",
        "Ecchi" to "31",
        "Escolar" to "37",
        "Espaço" to "65",
        "Esporte" to "49",
        "Família" to "40",
        "Fantasia" to "12",
        "Gore" to "53",
        "Guerra" to "4",
        "Harém" to "51",
        "História" to "5",
        "Horror" to "45",
        "Humor ácido" to "39",
        "Infantil" to "10",
        "Isekai" to "28",
        "Jogos" to "35",
        "Magia" to "33",
        "Mecha" to "59",
        "Militar" to "34",
        "Mistério" to "22",
        "Musical" to "41",
        "Policial" to "3",
        "Pós-Apocalíptico" to "19",
        "Psicológico" to "36",
        "Romance" to "25",
        "Sci-Fi" to "13",
        "Seinen" to "42",
        "Shōnen" to "20",
        "Shoujo" to "62",
        "Sitcom animado" to "17",
        "Slice of Life" to "48",
        "Sobrenatural" to "30",
        "Steampunk" to "38",
        "Studio Ghibli" to "64",
        "Super Poder" to "43",
        "Suspense" to "1",
        "Terror" to "6",
        "Thriller" to "11",
        "Tragédia" to "60",
        "Vampiros" to "55",
        "Yaoi" to "54",
        "Yuri" to "63",
    )

    private val RATINGS = listOf(
        "Todas" to "",
        "4 ou mais" to "4",
        "5 ou mais" to "5",
        "6 ou mais" to "6",
        "7 ou mais" to "7",
        "8 ou mais" to "8",
        "9 ou mais" to "9",
    )

    private val YEARS = listOf(
        "Todos" to "",
        "2010 - 2026" to "2010-2026",
        "2000 - 2009" to "2000-2009",
        "1990 - 1999" to "1990-1999",
        "1980 - 1989" to "1980-1989",
    )

    private val CATALOGS = listOf(
        "Animes" to "/animes",
        "Filmes" to "/filmes",
    )

    private val SORTS = listOf(
        "Mais recentes" to "",
        "Populares" to "popular",
        "Destaques" to "featured",
        "Lançamento" to "released",
        "Nota" to "imdb",
    )
}
