package eu.kanade.tachiyomi.animeextension.es.animedbs

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object AnimeDBSFilters {
    class OrderFilter : AnimeFilter.Select<String>("Ordenar por", arrayOf("Actualizados", "Más recientes", "A-Z"))
    class AudioFilter : AnimeFilter.Select<String>("Audio", arrayOf("Todos", "Subtitulado", "Latino"))
    class StatusFilter : AnimeFilter.Select<String>("Estado", arrayOf("Todos", "En emisión", "Finalizado"))
    class TypeFilter : AnimeFilter.Select<String>("Tipo", arrayOf("Todos", "TV", "Película", "OVA", "ONA", "Especial"))
    class GenreFilter : AnimeFilter.Select<String>("Género", arrayOf("Todos", "Acción", "Aventura", "Comedia", "Drama", "Ecchi", "Fantasía", "Harem", "Isekai", "Romance", "Shounen", "Sobrenatural", "Suspenso"))

    val FILTER_LIST = AnimeFilterList(OrderFilter(), AudioFilter(), StatusFilter(), TypeFilter(), GenreFilter())

    fun params(filters: AnimeFilterList): Map<String, String> {
        val order = filters.filterIsInstance<OrderFilter>().firstOrNull()?.state ?: 0
        val audio = filters.filterIsInstance<AudioFilter>().firstOrNull()?.state ?: 0
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.state ?: 0
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.state ?: 0
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.state ?: 0
        return buildMap {
            put("order", listOf("update", "latest", "title")[order])
            if (audio > 0) put("sub", listOf("", "Sub", "Lat")[audio])
            if (status > 0) put("status", listOf("", "Ongoing", "Completed")[status])
            if (type > 0) put("type", listOf("", "TV", "Movie", "OVA", "ONA", "Special")[type])
            if (genre > 0) put("genre", listOf("", "316", "314", "326", "621", "647", "315", "738", "466", "446", "325", "642", "614")[genre])
        }
    }
}
