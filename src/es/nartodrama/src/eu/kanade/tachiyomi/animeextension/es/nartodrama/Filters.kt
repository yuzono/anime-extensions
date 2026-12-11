package eu.kanade.tachiyomi.animeextension.es.nartodrama

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class OptionFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class SectionFilter : OptionFilter("Sección", SECTIONS)
class ProviderFilter : OptionFilter("Plataforma", arrayOf("Todas" to "") + PROVIDERS)
class GenreFilter : OptionFilter("Género", arrayOf("Todos" to "") + GENRES)
class TagFilter : OptionFilter("Etiqueta", arrayOf("Todas" to "") + TAGS)

fun filterList() = AnimeFilterList(
    AnimeFilter.Header("Solo se aplica un filtro: plataforma, género, etiqueta o sección, en ese orden"),
    SectionFilter(),
    ProviderFilter(),
    GenreFilter(),
    TagFilter(),
)

private val SECTIONS = arrayOf(
    "Populares" to "sort=popular",
    "Recientes" to "",
    "Películas y series" to "type=movie-series",
    "Anime" to "type=anime",
)

private val PROVIDERS = arrayOf(
    "AnyReel" to "anyreel", "BibiShort" to "bibishort", "CandyJar" to "candyjar", "CinerraShort" to "cinerrashort",
    "CubeTV" to "cubetv", "DotDrama" to "dotdrama", "DotDrama II" to "dotdrama2", "Dramabite" to "dramabite",
    "DramaBox" to "dramabox", "DramaNova" to "dramanova", "DramaShine" to "dramashine", "DramaShorts" to "dramashorts",
    "DramaTV" to "dramatv", "DramaWave" to "dramawave", "DreameShort" to "dreameshort", "FlareFlow" to "flareflow",
    "FlexTV" to "flextv", "FlickReels" to "flickreels", "FreeDrama" to "freedrama", "FreeReels" to "freereels",
    "Fun Drama" to "fundrama", "GoodShort" to "goodshort", "GoroGoro" to "gorogoro", "HappyShort" to "happyshort",
    "iDrama" to "idrama", "JoyReels" to "joyreels", "KalosTV" to "kalostv", "Melolo" to "melolo",
    "MicroDrama" to "microdrama", "MiniShorts" to "minishorts", "MinuteDrama" to "minutedrama", "MoboReels" to "moboreels",
    "My Drama" to "mydrama", "MyRelle" to "myrelle", "NetShort" to "netshort", "OhMyTV" to "ohmytv",
    "PineDrama" to "pinedrama", "Playlet" to "playlet", "RapidTV" to "rapidtv", "RapidTV II" to "rapidtv2",
    "RaptDrama" to "raptdrama", "Reelala" to "reelala", "ReelBuzz" to "reelbuzz", "Reelife" to "reelife",
    "ReelShort" to "reelshort", "SAROS TV" to "sarostv", "Sereal+" to "serealplus", "Shortical" to "shortical",
    "ShortMax" to "shortmax", "ShortPeak" to "shortpeak", "SixthShort" to "sixthshort", "StardustTV" to "stardusttv",
    "StarShort" to "starshort", "Storeel" to "storeel", "StoryReel" to "storyreel", "TopDrama" to "topdrama",
    "Velolo" to "velolo", "Vigloo" to "vigloo", "Vyntage" to "vyntage",
)

private val GENRES = arrayOf(
    "Acción" to "action", "Animación" to "animation", "Anime" to "anime", "Aventura" to "adventure",
    "Biografía" to "biography", "Ciencia ficción" to "sci-fi", "Comedia" to "comedy", "Corto" to "short",
    "Crimen" to "crime", "Deportes" to "sport", "Documental" to "documentary", "Drama" to "drama",
    "Drama moderno" to "modern-drama", "Familia" to "family", "Fantasía" to "fantasy", "Guerra" to "war",
    "Historia" to "history", "Misterio" to "mystery", "Música" to "music", "Romance" to "romance",
    "Suspenso" to "thriller", "Terror" to "horror",
)

private val TAGS = arrayOf(
    "Minidrama" to "minidrama", "Contraataque" to "contraataque", "Venganza" to "venganza", "Romance" to "romance",
    "Urbano" to "urbano", "Alta sociedad" to "alta-sociedad", "Masculino" to "masculino", "Femenino" to "femenino",
    "De cero a héroe" to "de-cero-a-heroe", "Moderno" to "moderno", "Fantasía" to "fantasia", "Aventura" to "aventura",
    "Viaje en el tiempo" to "viaje-en-el-tiempo", "CEO" to "ceo", "Familia" to "familia", "Sistema" to "sistema",
    "Vida urbana" to "vida-urbana", "Identidad oculta" to "identidad-oculta", "Renacimiento" to "renacimiento",
    "Hombre lobo" to "hombre-lobo", "Amor después del matrimonio" to "amor-despues-del-matrimonio",
    "Segunda oportunidad" to "segunda-oportunidad", "Realeza" to "realeza", "Triángulo amoroso" to "triangulo-amoroso",
    "Traición" to "traicion", "Mafia" to "mafia", "Embarazo" to "embarazo", "Reconciliación" to "reconciliacion",
    "Drama histórico" to "drama-historico", "Suspense" to "suspense",
)
