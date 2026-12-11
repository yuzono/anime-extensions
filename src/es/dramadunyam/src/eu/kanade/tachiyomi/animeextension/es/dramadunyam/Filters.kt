package eu.kanade.tachiyomi.animeextension.es.dramadunyam

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class OptionFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

/** Site sections. Values starting with `ranking:` map to the ranking period; the rest are `/api/series` types. */
class SectionFilter : OptionFilter("Sección", SECTIONS)
class PlatformFilter : OptionFilter("Plataforma", arrayOf("Todas" to "") + PLATFORMS.map { it to it })
class GenreFilter : OptionFilter("Género", arrayOf("Todos" to "") + GENRES)

fun filterList() = AnimeFilterList(
    AnimeFilter.Header("El ranking no se combina con la búsqueda ni con los demás filtros"),
    SectionFilter(),
    PlatformFilter(),
    GenreFilter(),
)

const val RANKING_PREFIX = "ranking:"

private val SECTIONS = arrayOf(
    "Populares" to "populer",
    "Nuevos" to "yeni",
    "Doblados" to "dublaj",
    "Más vistos hoy" to "bugun",
    "Más vistos este mes" to "bu-ay",
    "Todos" to "tumu",
    "Ranking del día" to "${RANKING_PREFIX}gun",
    "Ranking de la semana" to "${RANKING_PREFIX}hafta",
    "Ranking del mes" to "${RANKING_PREFIX}ay",
)

private val PLATFORMS = arrayOf(
    "AnaMana", "BibiShort", "BiliTV", "BlinkDrama", "BonusTV", "CubeTV", "DramaBite", "DramaBox", "DramaRush",
    "DramaShorts", "DramaVerse", "DramaWave", "Dramora", "FlareFlow", "FlexTV", "FlickReels", "flickshort",
    "FreeReels", "FunDrama", "GoldDrama", "GoodShort", "HappyShort", "iDrama", "Joyreels", "KalosTV",
    "LuminaReels", "Melolo", "MeloShort", "MicroDrama", "MiniShort", "MoboReels", "MoreShort", "My Drama",
    "My Muse", "NetShort", "PineDrama", "Playlet", "RadReels", "RapidTV", "ReelPine", "ReelShort", "Relala",
    "SarosTV", "SerialPlus", "ShortBox", "ShortMax", "Shorten", "ShortWave", "ShotShort", "SixthShort",
    "SnackShort", "SodaReels", "StarDust", "StarShort", "Storyreel", "TallFlix", "ToonShort", "TopDrama",
    "VibeShort", "Vigloo",
)

private val GENRES = arrayOf(
    "Acción" to "accion",
    "Amor después del matrimonio" to "amor-despues-del-matrimonio",
    "Amor dulce" to "amor-dulce",
    "Arrepentimiento tardío" to "arrepentimiento-tardio",
    "Bebé" to "bebe",
    "Bebé lindo" to "bebe-lindo",
    "Bebé secreto" to "bebe-secreto",
    "Castigo del karma" to "castigo-del-karma",
    "CEO" to "ceo",
    "Contraataque" to "contraataque",
    "Corazón roto" to "corazon-roto",
    "De débil a fuerte" to "de-debil-a-fuerte",
    "Después del divorcio" to "despues-del-divorcio",
    "Drama médico" to "drama-medico",
    "Ética familiar" to "etica-familiar",
    "Familia adinerada" to "familia-adinerada",
    "Familias de élite" to "familias-de-elite",
    "Fantasía" to "fantasia",
    "Fuerza oculta" to "fuerza-oculta",
    "Gran heroína" to "gran-heroina",
    "Heroína fuerte" to "heroina-fuerte",
    "Hombre lobo" to "hombre-lobo",
    "Identidad oculta" to "identidad-oculta",
    "Inversión de identidad" to "inversion-de-identidad",
    "Moderno" to "moderno",
    "Reconciliación" to "reconciliacion",
    "Redención" to "redencion",
    "Reencarnación" to "reencarnacion",
    "Renacimiento" to "renacimiento",
    "Romance moderno" to "romance-moderno",
    "Romántico" to "romantico",
    "Secreto" to "secreto",
    "Situación invertida" to "situacion-invertida",
    "Superación" to "superacion",
    "Traición" to "traicion",
    "Triángulo amoroso" to "triangulo-amoroso",
    "Venganza" to "venganza",
)
