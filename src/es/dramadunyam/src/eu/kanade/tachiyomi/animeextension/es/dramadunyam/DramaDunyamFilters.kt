package eu.kanade.tachiyomi.animeextension.es.dramadunyam

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object DramaDunyamFilters {
    private val sections = arrayOf("Automático", "Popular", "Nuevo", "Ranking", "Plataformas", "Doblados")
    private val platforms = arrayOf(
        "Todos", "ShortMax", "NetShort", "DramaBox", "DramaWave", "ReelShort", "StarDust", "DramaBite", "FlexTV", "FreeReels",
        "RapidTV", "SodaReels", "VibeShort", "ShortBox", "PineDrama", "StarShort", "ShortWave", "BiliTV", "Storyreel", "FlickReels",
        "GoldDrama", "GoodShort", "Joyreels", "KalosTV", "HappyShort", "FlareFlow", "SerialPlus", "iDrama", "Vigloo", "MoboReels",
        "Playlet", "CubeTV", "AnaMana", "BibiShort", "BlinkDrama", "DramaShorts", "dramaverse", "Dramora", "FunDrama", "LuminaReels",
        "MiniShort", "MoreShort", "My Drama", "My Muse", "SarosTV", "SixthShort", "SnackShort", "TallFlix", "ToonShort", "ShotShort",
        "RadReels", "BonusTV", "MicroDrama", "DramaRush", "Shorten", "MeloShort", "Melolo",
    )

    class SectionFilter : AnimeFilter.Select<String>("Sección", sections)
    class PlatformFilter : AnimeFilter.Select<String>("Plataforma", platforms)

    val FILTER_LIST = AnimeFilterList(SectionFilter(), PlatformFilter())

    fun section(filters: AnimeFilterList): String = filters.filterIsInstance<SectionFilter>().firstOrNull()?.let { sections[it.state] } ?: "Automático"

    fun platform(filters: AnimeFilterList): String = filters.filterIsInstance<PlatformFilter>().firstOrNull()?.let { platforms[it.state] }?.takeUnless { it == "Todos" }.orEmpty()
}
