package eu.kanade.tachiyomi.animeextension.es.animeonlineninja

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.lib.i18n.Intl

open class PathFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val path get() = options[state].second
}

class SectionFilter(intl: Intl) : PathFilter(intl["filter_section"], sections(intl))
class GenreFilter(intl: Intl) : PathFilter(intl["filter_genre"], arrayOf(intl["option_all"] to "") + GENRES.map { it.first to "genero/${it.second}" })
class YearFilter(intl: Intl) : PathFilter(intl["filter_year"], arrayOf(intl["option_all"] to "") + (2026 downTo 1970).map { "$it" to "release/$it" })

fun filterList(intl: Intl) = AnimeFilterList(
    AnimeFilter.Header(intl["filter_search_note"]),
    SectionFilter(intl),
    GenreFilter(intl),
    YearFilter(intl),
)

private fun sections(intl: Intl) = arrayOf(
    intl["section_trending"] to "tendencias",
    intl["section_top_rated"] to "ratings",
    intl["section_anime"] to "anime",
    intl["section_movies"] to "pelicula",
    intl["section_seasons"] to "temporada",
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
