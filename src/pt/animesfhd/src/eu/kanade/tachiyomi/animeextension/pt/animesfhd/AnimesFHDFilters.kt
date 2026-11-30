package eu.kanade.tachiyomi.animeextension.pt.animesfhd

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

object AnimesFHDFilters {
    /** "Animes" lists only series when browsing; a text search still finds movies unless "Filmes" is picked. */
    class Catalog : AnimeFilter.Select<String>("Catálogo", arrayOf("Animes", "Filmes"))

    class Audio : AnimeFilter.Select<String>("Áudio", arrayOf("Todos", "Dublado", "Legendado")) {
        val value get() = when (state) {
            1 -> "dublado"
            2 -> "legendado"
            else -> ""
        }
    }

    class Genre : AnimeFilter.Select<String>("Gênero", (listOf("Todos") + GENRES).toTypedArray()) {
        val value get() = if (state == 0) "" else values[state]
    }

    /**
     * "Padrão" keeps the default order (popularity when browsing, relevance when searching) and sends no "sort";
     * every other option, "Mais acessados" included, is sent explicitly.
     */
    class Sort : AnimeFilter.Select<String>("Ordenar por", SORTS.map { it.first }.toTypedArray()) {
        val value get() = SORTS[state].second
        val isDefault get() = state == 0
    }

    class Status : AnimeFilter.Select<String>("Status", STATUSES.map { it.first }.toTypedArray()) {
        val value get() = STATUSES[state].second
    }

    class Year : AnimeFilter.Select<String>("Ano", (listOf("Todos") + YEARS).toTypedArray()) {
        val value get() = if (state == 0) "" else values[state]
    }

    /** Same genre names the site catalog filters by (/animes?gen=). */
    val GENRES = listOf(
        "Ação", "Aventura", "Comédia", "Drama", "Ecchi", "Esporte", "Fantasia", "Ficção Científica",
        "Harém", "Isekai", "Mecha", "Mistério", "Musical", "Romance", "Seinen", "Shoujo", "Shounen",
        "Slice Of Life", "Sobrenatural", "Suspense", "Terror", "Vida Escolar", "Yaoi", "Yuri",
    )

    private val SORTS = listOf(
        "Padrão" to "",
        "Mais acessados" to "popular",
        "Novos episódios" to "new_episodes",
        "Melhores avaliações" to "rating",
        "Mais curtidos" to "likes",
        "Adicionados recentemente" to "latest",
        "Título (A–Z)" to "title",
    )

    private val STATUSES = listOf(
        "Todos" to "",
        "Em exibição" to "ongoing",
        "Finalizado" to "completed",
        "Em breve" to "upcoming",
    )

    private val YEARS = (Calendar.getInstance().get(Calendar.YEAR) + 1 downTo 1970).map { it.toString() }

    fun list() = AnimeFilterList(Sort(), Catalog(), Audio(), Genre(), Status(), Year())
}
