package eu.kanade.tachiyomi.animeextension.es.hentaijk

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl
import java.util.Calendar

internal fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
    GenreFilter(),
    LetterFilter(),
    StatusFilter(),
    YearFilter(),
    SortFilter(),
    OrderFilter(),
)

/** Adds the directory query parameters of the filters that are set. */
internal fun HttpUrl.Builder.addFilters(filters: AnimeFilterList) = apply {
    filters.filterIsInstance<QueryFilter>().forEach { filter ->
        filter.value.takeIf(String::isNotEmpty)?.let { addQueryParameter(filter.param, it) }
    }
}

internal open class QueryFilter(
    displayName: String,
    val param: String,
    private val options: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

private class GenreFilter :
    QueryFilter(
        "Género",
        "genero",
        listOf(
            "Sin género" to "",
            "Accion" to "accion",
            "Aventura" to "aventura",
            "Autos" to "autos",
            "Comedia" to "comedia",
            "Dementia" to "dementia",
            "Demonios" to "demonios",
            "Misterio" to "misterio",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Fantasía" to "fantasa",
            "Juegos" to "juegos",
            "Hentai" to "hentai",
            "Historico" to "historico",
            "Terror" to "terror",
            "Niños" to "nios",
            "Magia" to "magia",
            "Artes Marciales" to "artes-marciales",
            "Mecha" to "mecha",
            "Musica" to "musica",
            "Parodia" to "parodia",
            "Samurai" to "samurai",
            "Romance" to "romance",
            "Colegial" to "colegial",
            "Sci-Fi" to "sci-fi",
            "Shoujo" to "shoujo",
            "Shoujo Ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Shounen Ai" to "shounen-ai",
            "Space" to "space",
            "Deportes" to "deportes",
            "Super Poderes" to "super-poderes",
            "Vampiros" to "vampiros",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
            "Harem" to "harem",
            "Cosas de la vida" to "cosas-de-la-vida",
            "Sobrenatural" to "sobrenatural",
            "Militar" to "militar",
            "Policial" to "policial",
            "Psicologico" to "psicologico",
            "Thriller" to "thriller",
            "Seinen" to "seinen",
            "Josei" to "josei",
            "Español Latino" to "espaol-latino",
            "Escolares" to "escolares",
            "Orgias" to "orgias",
            "Virgenes" to "virgenes",
            "Anal" to "anal",
            "Maduras" to "maduras",
            "Ahegao" to "ahegao",
            "Tetonas" to "tetonas",
            "Incesto" to "incesto",
            "NTR" to "ntr",
            "Vanilla" to "vanilla",
            "Violacion" to "violacion",
            "Hardcore" to "hardcore",
            "Trio" to "trio",
            "Cowgirl" to "cowgirl",
            "Bondage" to "bondage",
            "Lolis" to "lolis",
            "Rubias" to "rubias",
            "Gay" to "gay",
            "Tentaculos" to "tentaculos",
            "Monstruos" to "monstruos",
            "Tsundere" to "tsundere",
            "Sin Censura" to "sin-censura",
            "Softcore" to "softcore",
            "Shota" to "shota",
            "Ninjas" to "ninjas",
            "Waifus" to "waifus",
            "Gordas" to "gordas",
            "Enfermeras" to "enfermeras",
            "Paizuri" to "paizuri",
            "Succubus" to "succubus",
            "Juegos sexuales" to "juegos-sexuales",
            "Netorare" to "netorare",
            "Petit" to "petit",
            "Maids" to "maids",
            "Rape" to "rape",
            "Gore" to "gore",
            "3D" to "3d",
            "Elfas" to "elfas",
            "Futanari" to "futanari",
        ),
    )

private class LetterFilter :
    QueryFilter(
        "Letra",
        "letra",
        listOf("Sin letra" to "") + ('A'..'Z').map { it.toString() to it.toString() },
    )

private class StatusFilter :
    QueryFilter(
        "Estado",
        "estado",
        listOf(
            "Ninguno" to "",
            "En emisión" to "emision",
            "Finalizado" to "finalizados",
            "Por estrenar" to "estrenos",
        ),
    )

private class YearFilter :
    QueryFilter(
        "Año",
        "fecha",
        listOf("Sin año" to "") + (Calendar.getInstance().get(Calendar.YEAR) downTo 1981).map { it.toString() to it.toString() },
    )

private class SortFilter :
    QueryFilter(
        "Ordenar por",
        "filtro",
        listOf(
            "Fecha" to "",
            "Nombre" to "nombre",
            "Votos" to "popularidad",
            "Vistas" to "views",
        ),
    )

private class OrderFilter :
    QueryFilter(
        "Orden",
        "orden",
        listOf(
            "Descendente" to "",
            "Ascendente" to "asc",
        ),
    )
