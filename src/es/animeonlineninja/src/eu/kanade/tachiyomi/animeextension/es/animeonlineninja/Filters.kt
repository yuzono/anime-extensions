package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class PathFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val path get() = options[state].second
}

class SectionFilter : PathFilter("Sección", SECTIONS)
class GenreFilter : PathFilter("Género", arrayOf("Todos" to "") + GENRES.map { it.first to "genero/${it.second}" })
class YearFilter : PathFilter("Año", arrayOf("Todos" to "") + (2026 downTo 1970).map { "$it" to "release/$it" })

fun filterList() = AnimeFilterList(
    AnimeFilter.Header("Los filtros no se combinan con la búsqueda por texto; se aplica el año, luego el género y por último la sección"),
    SectionFilter(),
    GenreFilter(),
    YearFilter(),
)

private val SECTIONS = arrayOf(
    "Tendencias" to "tendencias",
    "Mejor valorados" to "ratings",
    "Anime" to "anime",
    "Películas" to "pelicula",
    "Temporadas" to "temporada",
)

private val GENRES = arrayOf(
    "Acción" to "accion", "Animación" to "animacion", "Antropomórfico" to "antropomorfico",
    "Artes Marciales" to "artes-marciales", "Audio Castellano" to "audio-castellano", "Audio Latino" to "audio-latino",
    "Aventura" to "aventura", "BL" to "bl", "Carreras" to "carreras", "Ciencia Ficción" to "ciencia-ficcion",
    "Comedia" to "comedia", "Cosas de la vida" to "cosas-de-la-vida", "Crimen" to "crime", "Deportes" to "deportes",
    "Detectives" to "detectives", "Drama" to "drama", "Ecchi" to "ecchi", "Elenco Adulto" to "elenco-adulto",
    "Erótico" to "erotico", "Escolares" to "escolares", "Espacial" to "espacial", "Familia" to "familia",
    "Fantasía" to "fantasia", "GL" to "gl", "Gore" to "gore", "Gourmet" to "gourmet",
    "Guerra y política" to "guerra-y-politica", "Harem" to "harem", "Hentai" to "hentai", "Histórico" to "historico",
    "Idol" to "idol", "Idols (Hombre)" to "idols-hombre", "Idols (Mujer)" to "idols-mujer", "Infantil" to "infantil",
    "Isekai" to "isekai", "Josei" to "josei", "Juegos Estrategia" to "juegos-estrategia", "Kids" to "kids",
    "Mahou Shoujo" to "mahou-shoujo", "Mecha" to "mecha", "Militar" to "militar", "Misterio" to "misterio",
    "Mitología" to "mitologia", "Música" to "musica", "Parodia" to "parodia", "Psicológico" to "psicologico",
    "Recuentos de la Vida" to "recuentos-de-la-vida", "Romance" to "romance", "Samurai" to "samurai",
    "Sci-Fi" to "sci-fi", "Seinen" to "seinen", "Shoujo" to "shoujo", "Shoujo Ai" to "shoujo-ai",
    "Shounen" to "shounen", "Shounen Ai" to "shounen-ai", "Slice of Life" to "slice-of-life",
    "Sobrenatural" to "sobrenatural", "Superpoderes" to "superpoderes", "Suspenso" to "suspenso",
    "Terror" to "terror", "Thriller" to "thriller",
)
