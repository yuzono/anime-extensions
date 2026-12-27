package eu.kanade.tachiyomi.animeextension.es.asialiveaction

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl
import java.util.Calendar

internal fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
    CheckBoxGroup("Tipo", "tipo[]", TYPES),
    CheckBoxGroup("Estado", "estado[]", STATUSES),
    CheckBoxGroup("País", "pais[]", COUNTRIES),
    CheckBoxGroup("Idioma", "idioma[]", LANGUAGES),
    CheckBoxGroup("Adaptación", "adaptacion[]", ADAPTATIONS),
    CheckBoxGroup("Género", "genero[]", GENRES),
    SelectFilter("Estreno", "estreno[]", years()),
    SelectFilter("Letra", "letra", LETTERS),
)

internal interface UrlFilter {
    fun addTo(url: HttpUrl.Builder)
}

internal class CheckBoxValue(name: String, val value: String) : AnimeFilter.CheckBox(name)

internal class CheckBoxGroup(
    name: String,
    private val param: String,
    options: List<Pair<String, String>>,
) : AnimeFilter.Group<CheckBoxValue>(name, options.map { CheckBoxValue(it.first, it.second) }),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        state.filter { it.state }.forEach { url.addQueryParameter(param, it.value) }
    }
}

internal class SelectFilter(
    name: String,
    private val param: String,
    private val options: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        val value = options[state].second
        if (value.isNotEmpty()) url.addQueryParameter(param, value)
    }
}

private const val ALL = "<Todos>"

private fun years(): List<Pair<String, String>> {
    val current = Calendar.getInstance().get(Calendar.YEAR)
    return listOf(ALL to "") + (current downTo 1950).map { it.toString() to it.toString() }
}

private val LETTERS = listOf(ALL to "", "#" to "0-9") + ('A'..'Z').map { it.toString() to it.toString() }

private val TYPES = listOf(
    "Películas" to "peliculas",
    "Series" to "series",
)

private val STATUSES = listOf(
    "En publicación" to "en-publicacion",
    "Finalizado" to "finalizado",
)

private val COUNTRIES = listOf(
    "Japón" to "japon",
    "Corea" to "corea",
    "China" to "china",
    "Hong Kong" to "hong-kong",
    "Tailandia" to "tailandia",
    "Taiwán" to "taiwan",
    "Filipinas" to "filipinas",
    "Vietnam" to "vietnam",
)

private val LANGUAGES = listOf(
    "Subtitulado" to "subtitulado",
    "Doblado" to "doblado",
    "Audio Latino" to "audio-latino",
    "Audio Español" to "audio-espanol",
)

private val ADAPTATIONS = listOf(
    "Historia original" to "historia-original",
    "Live Action" to "live-action",
    "Adaptación de manga" to "adaptacion-de-manga",
    "Adaptación de novela" to "adaptacion-de-novela",
    "Adaptación de webtoon" to "adaptacion-de-webtoon",
    "Adaptación de webcomic" to "adaptacion-de-webcomic",
    "Adaptación de vida real" to "adaptacion-de-vida-real",
    "Adaptación de anime" to "adaptacion-de-anime",
    "Adaptación de leyenda" to "adaptacion-de-leyenda",
    "Adaptación de libro" to "adaptacion-de-libro",
    "Adaptación de manhwa" to "adaptacion-de-manhwa",
    "Adaptación de manhua" to "adaptacion-de-manhua",
    "Adaptación de videojuego" to "adaptacion-de-videojuego",
    "Adaptación de auto novela" to "adaptacion-de-auto-novela",
    "Adaptación de novela celular" to "adaptacion-de-novela-celular",
)

private val GENRES = listOf(
    "Acción" to "accion",
    "Acción intensa" to "accion-intensa",
    "Artes marciales" to "artes-marciales",
    "Bélico" to "belico",
    "Chanbara / Samurái" to "chanbara-samurai",
    "Espionaje" to "espionaje",
    "Policial" to "policial",
    "Superhéroes" to "superheroes",
    "Wuxia" to "wuxia",
    "Adulto" to "adulto",
    "Gore" to "gore",
    "Sexual explícito" to "sexual-explicito",
    "Sexual sugerente" to "sexual-sugerente",
    "Violencia explícita" to "violencia-explicita",
    "Animación" to "animacion",
    "Anime" to "anime",
    "CGI / 3D" to "cgi-3d",
    "Donghua" to "donghua",
    "Webtoon animado / Aeni" to "aeni",
    "Aventura" to "aventura",
    "Exploración" to "exploracion",
    "Fantasía" to "fantasia",
    "Viajes" to "viajes",
    "Ciencia Ficción" to "ciencia-ficcion",
    "Cyberpunk" to "cyberpunk",
    "Espacial" to "espacial",
    "Extraterrestres" to "extraterrestres",
    "Post-apocalíptico" to "post-apocaliptico",
    "Viajes en el tiempo" to "viajes-en-el-tiempo",
    "Comedia" to "comedia",
    "Hilarante" to "hilarante",
    "Humor negro" to "humor-negro",
    "Parodia" to "parodia",
    "Crimen organizado" to "crimen-organizado",
    "Corrupción" to "corrupcion",
    "Gánster" to "ganster",
    "Pandillas" to "pandillas",
    "Yakuza" to "yakuza",
    "Deporte" to "deporte",
    "Arquería" to "arqueria",
    "Atletismo" to "atletismo",
    "Automovilismo" to "automovilismo",
    "Baloncesto" to "baloncesto",
    "Béisbol" to "beisbol",
    "Boxeo" to "boxeo",
    "Ciclismo" to "ciclismo",
    "Deportes de tabla" to "deportes-de-tabla",
    "eSports" to "esports",
    "Fútbol" to "futbol",
    "Gimnasia" to "gimnasia",
    "Lucha libre" to "lucha-libre",
    "Natación" to "natacion",
    "Tenis" to "tenis",
    "Voleibol" to "voleibol",
    "Drama" to "drama",
    "Amistad" to "amistad",
    "Familiar" to "familiar",
    "Juegos y Estrategia" to "juegos-y-estrategia",
    "Juvenil" to "juvenil",
    "Médico" to "medico",
    "Vida cotidiana" to "vida-cotidiana",
    "Gastronómico" to "gastronomico",
    "Chef" to "chef",
    "Cocina" to "cocina",
    "Competencia culinaria" to "competencia-culinaria",
    "Repostería" to "reposteria",
    "Restaurantes" to "restaurantes",
    "Histórico" to "historico",
    "Biográfico" to "biografico",
    "Drama histórico" to "drama-historico",
    "Épico" to "epico",
    "Música" to "musica",
    "Comedia musical" to "comedia-musical",
    "Drama musical" to "drama-musical",
    "Espectáculo musical" to "espectaculo-musical",
    "Naturaleza" to "naturaleza",
    "Animales" to "animales",
    "Desastres naturales" to "desastres-naturales",
    "Grandes Paisajes" to "grandes-paisajes",
    "Vegetación" to "vegetacion",
    "Romance" to "romance",
    "BL" to "bl",
    "Comedia romántica" to "comedia-romantica",
    "GL" to "gl",
    "Romance escolar" to "romance-escolar",
    "Romance juvenil" to "romance-juvenil",
    "Romántico" to "romantico",
    "Tragedia romántica" to "tragedia-romantica",
    "Sobrenatural" to "sobrenatural",
    "Criaturas sobrenaturales" to "criaturas-sobrenaturales",
    "Espíritus / Fantasmas" to "espiritus-fantasmas",
    "Fenómenos paranormales" to "fenomenos-paranormales",
    "Magia" to "magia",
    "Mitología" to "mitologia",
    "Reencarnación" to "reencarnacion",
    "Superpoderes" to "superpoderes",
    "Suspenso" to "suspenso",
    "Crimen y Justicia" to "crimen-y-justicia",
    "Intrigante" to "intrigante",
    "Misterio" to "misterio",
    "Thriller Psicológico" to "thriller-psicologico",
    "Tecnología" to "tecnologia",
    "Hacking / Ciberseguridad" to "hacking-ciberseguridad",
    "Inteligencia Artificial" to "inteligencia-artificial",
    "Nanotecnología / Biotecnología" to "nanotecnologia-biotecnologia",
    "Realidad Virtual / Aumentada" to "realidad-virtual-aumentada",
    "Robots / Cyborgs" to "robots-cyborgs",
    "Terror" to "terror",
    "Asesinos / Psicópatas" to "asesinos-psicopatas",
    "Casas embrujadas" to "casas-embrujadas",
    "Horror psicológico" to "horror-psicologico",
    "Monstruos / Criaturas" to "monstruos-criaturas",
    "Poseídos / Exorcismos" to "poseidos-exorcismos",
    "Tokusatsu" to "tokusatsu",
    "Henshin" to "henshin",
    "Kaiju" to "kaiju",
    "Mecha" to "mecha",
    "Sentai" to "sentai",
)
