package eu.kanade.tachiyomi.animeextension.pt.animeq

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay.UriPartFilter
import java.util.Calendar

object AnimeQFilters {
    class AudioFilter :
        UriPartFilter(
            "Áudio",
            arrayOf(
                Pair("Todos", ""),
                Pair("Dublado", "tipo/dublado"),
                Pair("Legendado", "tipo/legendado"),
            ),
        )

    class CatalogFilter :
        UriPartFilter(
            "Catálogo",
            arrayOf(
                Pair("Todos", ""),
                Pair("Tendências", "trending"),
                Pair("Filmes", "filme"),
                Pair("Donghua", "genre/donghua"),
                Pair("Manhwa", "genre/manhwa"),
            ),
        )

    abstract class SelectFilter(
        name: String,
        private val options: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        val selected
            get() = options[state].second
    }

    class OrderByFilter :
        SelectFilter(
            "Ordenar Por",
            arrayOf(
                Pair("Mais recentes", ""),
                Pair("A–Z", "title_asc"),
                Pair("Z–A", "title_desc"),
                Pair("Melhor avaliados", "rating"),
                Pair("Mais vistos", "views"),
                Pair("Mais antigos", "oldest"),
            ),
        )

    class YearFilter :
        SelectFilter(
            "Ano",
            arrayOf(Pair("Todos os anos", "")) +
                (Calendar.getInstance().get(Calendar.YEAR) downTo 1966)
                    .map { Pair(it.toString(), it.toString()) },
        )

    data class FilterSearchParams(
        val orderBy: String? = null,
        val year: String? = null,
    )

    internal fun getSearchParameters(filters: AnimeFilterList): FilterSearchParams {
        val orderByFilter = filters.find { it is OrderByFilter } as? OrderByFilter
        val yearFilter = filters.find { it is YearFilter } as? YearFilter
        return FilterSearchParams(
            orderBy = orderByFilter?.selected,
            year = yearFilter?.selected,
        )
    }
}
