package eu.kanade.tachiyomi.animeextension.es.tvanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl

open class QueryFilter(
    displayName: String,
    private val parameter: String,
    private val options: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    fun applyTo(url: HttpUrl.Builder) {
        val value = options[state].second
        if (value.isNotEmpty()) url.addQueryParameter(parameter, value)
    }
}

class TypeFilter : QueryFilter("Tipo", "type", TYPES)
class GenreFilter : QueryFilter("Género", "genre", GENRES)
class StatusFilter : QueryFilter("Estado", "status", STATUSES)
class SortFilter : QueryFilter("Ordenar por", "sort", SORTS)

class YearFilter(displayName: String, private val parameter: String) : AnimeFilter.Text(displayName) {
    fun applyTo(url: HttpUrl.Builder) {
        state.trim().toIntOrNull()?.let { url.addQueryParameter(parameter, it.toString()) }
    }
}

fun filterList() = AnimeFilterList(
    TypeFilter(),
    GenreFilter(),
    StatusFilter(),
    SortFilter(),
    AnimeFilter.Separator(),
    YearFilter("Año desde", "year_min"),
    YearFilter("Año hasta", "year_max"),
)

fun HttpUrl.Builder.applyFilters(filters: AnimeFilterList) = apply {
    filters.filterIsInstance<QueryFilter>().forEach { it.applyTo(this) }
    filters.filterIsInstance<YearFilter>().forEach { it.applyTo(this) }
}

private val ANY = "Todos" to ""

private val TYPES = arrayOf(
    ANY,
    "TV Anime" to "TV Anime",
    "Película" to "Película",
    "OVA" to "OVA",
    "ONA" to "ONA",
    "Especial" to "Especial",
)

private val STATUSES = arrayOf(
    ANY,
    "En emisión" to "airing",
    "Finalizado" to "finished",
    "Próximamente" to "upcoming",
)

private val SORTS = arrayOf(
    "Predeterminado" to "",
    "Mejor valorados" to "rating",
    "Más recientes" to "newest",
    "Más antiguos" to "oldest",
    "Nombre" to "title",
)

private val GENRES = arrayOf(
    ANY,
    "3D" to "3d",
    "Acción" to "accion",
    "Ahegao" to "ahegao",
    "Anal" to "anal",
    "Antropomórfico" to "antropomorfico",
    "Artes Marciales" to "artes-marciales",
    "Aventura" to "aventura",
    "Bondage" to "bondage",
    "Carreras" to "carreras",
    "Casadas" to "casadas",
    "Chikan" to "chikan",
    "Ciencia Ficción" to "ciencia-ficcion",
    "Comedia" to "comedia",
    "Deportes" to "deportes",
    "Detectives" to "detectives",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Elenco Adulto" to "elenco-adulto",
    "Elfas" to "elfas",
    "Enfermeras" to "enfermeras",
    "Escolares" to "escolares",
    "Espacial" to "espacial",
    "Fantasía" to "fantasia",
    "Futanari" to "futanari",
    "Gal" to "gal",
    "Gore" to "gore",
    "Gourmet" to "gourmet",
    "Hardcore" to "hardcore",
    "Harem" to "harem",
    "Histórico" to "historico",
    "Idols (Hombre)" to "idols-hombre",
    "Idols (Mujer)" to "idols-mujer",
    "Incesto" to "incesto",
    "Infantil" to "infantil",
    "Isekai" to "isekai",
    "Josei" to "josei",
    "Juegos Estrategia" to "juegos-estrategia",
    "Juegos Sexuales" to "juegos-sexuales",
    "Mahou Shoujo" to "mahou-shoujo",
    "Maids" to "maids",
    "Mecha" to "mecha",
    "Milfs" to "milfs",
    "Militar" to "militar",
    "Misterio" to "misterio",
    "Mitología" to "mitologia",
    "Música" to "musica",
    "Netorare" to "netorare",
    "Ninfomania" to "ninfomania",
    "Ninjas" to "ninjas",
    "Orgias" to "orgias",
    "Oyakodon" to "oyakodon",
    "Paizuri" to "paizuri",
    "Parodia" to "parodia",
    "Petit" to "petit",
    "Psicológico" to "psicologico",
    "Recuentos de la Vida" to "recuentos-de-la-vida",
    "Romance" to "romance",
    "Samurai" to "samurai",
    "Seinen" to "seinen",
    "Shota" to "shota",
    "Shoujo" to "shoujo",
    "Shoujo Ai" to "shoujo-ai",
    "Shounen" to "shounen",
    "Shounen Ai" to "shounen-ai",
    "Sobrenatural" to "sobrenatural",
    "Softcore" to "softcore",
    "Succubus" to "succubus",
    "Superpoderes" to "superpoderes",
    "Suspenso" to "suspenso",
    "Teacher" to "teacher",
    "Tentaculos" to "tentaculos",
    "Terror" to "terror",
    "Tetonas" to "tetonas",
    "Threesome" to "threesome",
    "Vampiros" to "vampiros",
    "Vanilla" to "vanilla",
    "Violacion" to "violacion",
    "Virgenes" to "virgenes",
    "Yaoi" to "yaoi",
    "Yuri" to "yuri",
)
