package eu.kanade.tachiyomi.animeextension.es.nartodrama

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object NartoDramaFilters {
    private val sections = arrayOf("Inicio", "Destacados", "Más recientes", "Más populares")
    private val providers = arrayOf(
        "Todos", "AnyReel", "BibiShort", "BiliTV", "CandyJar", "CubeTV", "DotDrama", "DotDrama II", "DramaBite", "DramaBox",
        "DramaNova", "DramaShine", "DramaShorts", "DramaTV", "DramaWave", "DreameShort", "FlareFlow", "FlickReels", "FlexTV",
        "FreeDrama", "FreeReels", "Fun Drama", "GoodShort", "GoroGoro", "HappyShort", "iDrama", "JoyReels", "KalosTV", "Melolo",
        "MicroDrama", "MiniShorts", "MinuteDrama", "MoboReels", "MovieBox", "My Drama", "MyRelle", "NetShort", "OhMyTV", "PineDrama",
        "Playlet", "RapidTV", "RapidTV II", "RaptDrama", "Reelala", "ReelBuzz", "Reelife", "ReelShort", "SarosTV", "SerealPlus",
        "Shortical", "ShortMax", "SixthShort", "StarShort", "StardustTV", "Storeel", "StoryReel", "TopDrama", "VibeShort", "Vigloo",
    )
    private val tags = arrayOf(
        "Todos", "Minidrama", "Contraataque", "Venganza", "Romance", "Urbano", "Masculino", "De cero a héroe", "Viaje en el tiempo",
        "Alta sociedad", "Fantasía", "Moderno", "CEO", "Sistema", "Familia", "Identidad Oculta", "Renacimiento", "Amor moderno", "Tensión romántica",
        "Jefa", "Superpoder", "Amor difícil", "Almas gemelas", "Director general", "Juventud", "Amor después del matrimonio", "Crecimiento femenino",
        "Vida urbana", "Segunda oportunidad", "Remontada", "Niños monos", "Realeza", "Giro de identidad", "Hombre lobo alfa", "Dulce", "Suspense",
        "Drama histórico", "Triángulo amoroso", "Romántico", "Mafia", "Traición", "Harén", "Amor a primera vista", "Antigüedad", "Protagonista femenina fuerte",
        "Bebés lindos", "Reconciliación", "Embarazo", "Documental", "Crimen", "Ciencia ficción", "Misterio", "Corto", "Animación", "Deportes",
    )

    class SectionFilter : AnimeFilter.Select<String>("Sección", sections)
    class ProviderFilter : AnimeFilter.Select<String>("Plataforma", providers)
    class TagFilter : AnimeFilter.Select<String>("Etiqueta", tags)

    val FILTER_LIST = AnimeFilterList(SectionFilter(), ProviderFilter(), TagFilter())

    fun section(filters: AnimeFilterList) = filters.filterIsInstance<SectionFilter>().firstOrNull()?.let { sections[it.state] } ?: "Inicio"
    fun provider(filters: AnimeFilterList) = filters.filterIsInstance<ProviderFilter>().firstOrNull()?.let { providers[it.state] }?.takeUnless { it == "Todos" }.orEmpty()
    fun tag(filters: AnimeFilterList) = filters.filterIsInstance<TagFilter>().firstOrNull()?.let { tags[it.state] }?.takeUnless { it == "Todos" }.orEmpty()
}
