package eu.kanade.tachiyomi.animeextension.es.nartodrama

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.lib.i18n.Intl

open class OptionFilter(displayName: String, private val options: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class SectionFilter(intl: Intl) : OptionFilter(intl["filter_section"], sections(intl))
class ProviderFilter(intl: Intl) : OptionFilter(intl["filter_provider"], arrayOf(intl["option_all_feminine"] to "") + PROVIDERS)
class GenreFilter(intl: Intl) : OptionFilter(intl["filter_genre"], arrayOf(intl["option_all_masculine"] to "") + GENRES)

// The site finds a tag in any language, but only names it in the one it was written in.
class TagFilter(intl: Intl, language: String) : OptionFilter(intl["filter_tag"], arrayOf(intl["option_all_feminine"] to "") + if (language.startsWith("es")) SPANISH_TAGS else ENGLISH_TAGS)

fun filterList(intl: Intl, language: String) = AnimeFilterList(
    AnimeFilter.Header(intl["filter_single_note"]),
    ProviderFilter(intl),
    GenreFilter(intl),
    TagFilter(intl, language),
    SectionFilter(intl),
)

const val POPULAR_PATH = "/?sort=popular"

private fun sections(intl: Intl) = arrayOf(
    intl["section_popular"] to POPULAR_PATH,
    intl["section_featured"] to "/featured",
    intl["section_all"] to "/",
    intl["section_movies_series"] to "/?type=movie-series",
    intl["section_anime"] to "/?type=anime",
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

private val SPANISH_TAGS = arrayOf(
    "Minidrama" to "minidrama", "Contraataque" to "contraataque", "Venganza" to "venganza", "Romance" to "romance",
    "Urbano" to "urbano", "Alta sociedad" to "alta-sociedad", "Masculino" to "masculino", "Femenino" to "femenino",
    "De cero a héroe" to "de-cero-a-heroe", "Moderno" to "moderno", "Fantasía" to "fantasia", "Aventura" to "aventura",
    "Viaje en el tiempo" to "viaje-en-el-tiempo", "CEO" to "ceo", "Familia" to "familia", "Sistema" to "sistema",
    "Vida urbana" to "vida-urbana", "Identidad oculta" to "identidad-oculta", "Renacimiento" to "renacimiento",
    "Hombre lobo" to "hombre-lobo", "Amor después del matrimonio" to "amor-despues-del-matrimonio",
    "Segunda oportunidad" to "segunda-oportunidad", "Realeza" to "realeza", "Triángulo amoroso" to "triangulo-amoroso",
    "Traición" to "traicion", "Mafia" to "mafia", "Embarazo" to "embarazo", "Reconciliación" to "reconciliacion",
    "Drama histórico" to "drama-historico", "Suspense" to "suspense",
    "Actualidad" to "actualidad", "Un romance complicado" to "un-romance-complicado", "Amor moderno" to "amor-moderno",
    "Familia y ética" to "familia-y-etica", "Fuerte Plomo Femenino" to "fuerte-plomo-femenino", "Jefa" to "jefa",
    "Superpoder" to "superpoder", "Tensión romántica" to "tension-romantica",
    "Crecimiento femenino" to "crecimiento-femenino", "Lazos familiares" to "lazos-familiares",
    "Amor difícil" to "amor-dificil", "Bofetada en la cara" to "bofetada-en-la-cara", "Juventud" to "juventud",
    "Director general" to "director-general", "Almas gemelas" to "almas-gemelas",
    "Protagonista femenina fuerte" to "protagonista-femenina-fuerte", "Superpoderes" to "superpoderes",
    "Imaginación urbana" to "imaginacion-urbana", "Identidad secreta" to "identidad-secreta",
    "Familia adinerada" to "familia-adinerada", "High society" to "high-society", "Hombre lobo" to "hombre-lobo-2",
    "Heredera" to "heredera", "Niños monos" to "ninos-monos", "Imaginación masculina" to "imaginacion-masculina",
    "Superación" to "superacion", "Identidades equivocadas" to "identidades-equivocadas",
    "Haciéndose el tonto" to "haciendose-el-tonto", "Imaginación" to "imaginacion", "Urban" to "urban",
    "Fantasía urbana" to "fantasia-urbana", "Alpha" to "alpha", "Dulce mimo" to "dulce-mimo",
    "Hombre lobo alfa" to "hombre-lobo-alfa", "Revenge" to "revenge", "Dulce" to "dulce", "Romántico" to "romantico",
    "Amantes por contrato" to "amantes-por-contrato", "Id. oculta" to "id-oculta", "Heroína" to "heroina",
    "Amor a primera vista" to "amor-a-primera-vista", "Multimillonario" to "multimillonario",
    "Romance del período" to "romance-del-periodo", "Vida de matrimonio" to "vida-de-matrimonio",
    "Fantasy" to "fantasy", "Antigüedad" to "antiguedad", "Drama familiar" to "drama-familiar",
    "Gángster" to "gangster", "Amor dulce" to "amor-dulce", "Harén" to "haren", "Tangled romance" to "tangled-romance",
    "Desequilibrio de poder" to "desequilibrio-de-poder", "Drama del período" to "drama-del-periodo",
)

private val ENGLISH_TAGS = arrayOf(
    "Drama" to "drama", "Revenge" to "revenge", "Counterattack" to "counterattack", "Romance" to "romance",
    "High Society" to "high-society", "Modern" to "modern", "Fantasy" to "fantasy", "Urban" to "urban", "CEO" to "ceo",
    "Zero to Hero" to "zero-to-hero", "Hidden Identity" to "hidden-identity", "Time Travel" to "time-travel",
    "Strong Female Lead" to "strong-female-lead", "Family" to "family", "Male Lead" to "male-lead-2",
    "Tangled romance" to "tangled-romance", "Modern day" to "modern-day", "Tit for Tat" to "tit-for-tat",
    "System" to "system", "Rebirth" to "rebirth", "Urban Life" to "urban-life", "Boss lady" to "boss-lady",
    "Mafia" to "mafia", "Family Bonds" to "family-bonds", "Family & ethics" to "family-ethics-2",
    "Secret Identity" to "secret-identity", "Second Chance" to "second-chance", "Betrayal" to "betrayal",
    "Romantic tension" to "romantic-tension", "Love After Marriage" to "love-after-marriage", "Werewolf" to "werewolf",
    "Elite Families" to "elite-families", "Payback" to "payback", "Female Growth" to "female-growth",
    "Superpowers" to "superpowers", "Sweet Romance" to "sweet-romance", "Modern Love" to "modern-love",
    "Heiress" to "heiress", "Angsty Love" to "angsty-love", "Comeback" to "comeback", "Youth" to "youth",
    "Love Triangle" to "love-triangle", "Billionaire" to "billionaire", "Underdog Rise" to "underdog-rise",
    "Reconciliation" to "reconciliation", "Woman" to "woman", "Reversal of Fortune" to "reversal-of-fortune",
    "Cute Kids" to "cute-kids", "Super Power" to "super-power", "Female" to "female",
    "Identity Twist" to "identity-twist", "Thriller" to "thriller", "Fated Lovers" to "fated-lovers",
    "Dark Romance" to "dark-romance", "Ancient" to "ancient", "Playing Dumb" to "playing-dumb",
    "Mistaken identities" to "mistaken-identities", "Adventure" to "adventure", "The Comeback" to "the-comeback",
    "Forbidden Love" to "forbidden-love", "Grassroots" to "grassroots", "Flash Marriage" to "flash-marriage",
    "Contemporary" to "contemporary", "Plot" to "plot", "Contract Lovers" to "contract-lovers",
    "Family Drama" to "family-drama", "Royalty" to "royalty", "Alpha" to "alpha", "Redemption" to "redemption",
    "Sweet Love" to "sweet-love", "Modern Romance" to "modern-romance",
)

/** The languages of the site, whose value goes in its lang parameter. */
val LANGUAGES = arrayOf(
    "Español" to "es-ES", "English" to "en-US", "Bahasa Indonesia" to "id-ID", "日本語" to "ja-JP", "한국어" to "ko-KR",
    "繁體中文" to "zh-TW", "ภาษาไทย" to "th-TH", "Deutsch" to "de-DE", "Português" to "pt-PT", "Français" to "fr-FR",
    "العربية" to "ar-SA", "Tiếng Việt" to "vi-VN", "Русский" to "ru-RU", "Italiano" to "it-IT", "Türkçe" to "tr-TR",
    "Filipino" to "tl-PH", "Melayu" to "ms-MY", "हिन्दी" to "hi-IN", "தமிழ்" to "ta-IN", "తెలుగు" to "te-IN",
    "বাংলা" to "bn-BD", "Polski" to "pl-PL",
)
