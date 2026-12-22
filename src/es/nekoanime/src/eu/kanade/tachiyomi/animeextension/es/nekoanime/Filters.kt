package eu.kanade.tachiyomi.animeextension.es.nekoanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

internal val GENRES = listOf(
    "Acción" to "accion",
    "Aventura" to "aventura",
    "Carreras" to "autos",
    "Comedia" to "comedia",
    "Vanguardia" to "demencia",
    "Mitología" to "demonios",
    "Misterio" to "misterio",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Fantasía" to "fantasia",
    "Juego de Estrategia" to "juegos",
    "Histórico" to "historico",
    "Horror" to "terror",
    "Niños" to "ninos",
    "Magia" to "magia",
    "Artes Marciales" to "artes-marciales",
    "Mecha" to "mecha",
    "Música" to "musica",
    "Parodia" to "parodia",
    "Samurai" to "samurai",
    "Romance" to "romance",
    "Escolar" to "colegial",
    "Sci-Fi" to "sci-fi",
    "Shoujo" to "shoujo",
    "Girls Love" to "girls-love",
    "Shounen" to "shounen",
    "Boys Love" to "boys-love",
    "Espacio" to "space",
    "Deportes" to "Deportes", // The site uses a capitalized slug for this genre
    "Superpoderes" to "super-poderes",
    "Vampiros" to "vampiros",
    "Isekai" to "isekai",
    "Erótica" to "erotica",
    "Harem" to "harem",
    "Recuentos de la Vida" to "slice-of-life",
    "Sobrenatural" to "sobrenatural",
    "Militar" to "militar",
    "Detective" to "policial",
    "Psicológico" to "psicologico",
    "Suspenso" to "thriller",
    "Seinen" to "seinen",
    "Josei" to "josei",
    "Viaje en el Tiempo" to "time-travel",
    "Delincuentes" to "delincuentes",
    "Polígono Amoroso" to "love-polygon",
    "Gore" to "gore",
    "Elenco Adulto" to "adult-cast",
    "Reencarnación" to "reencarnacion",
    "Supervivencia" to "survival",
)

class GenreFilter :
    AnimeFilter.Select<String>(
        "Género",
        arrayOf("(Ninguno)") + GENRES.map { it.first },
        1, // Acción, matching the popular listing
    ) {
    fun toSlug(): String? = GENRES.getOrNull(state - 1)?.second
    }
