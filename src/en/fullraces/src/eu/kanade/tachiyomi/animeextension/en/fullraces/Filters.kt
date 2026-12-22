package eu.kanade.tachiyomi.animeextension.en.fullraces

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

internal fun getFullracesFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores the category"),
    CategoryFilter(),
)

internal class CategoryFilter : AnimeFilter.Select<String>("Category", CATEGORIES.map { it.first }.toTypedArray()) {
    val path get() = CATEGORIES[state].second
}

private val CATEGORIES = arrayOf(
    "All replays" to "/",
    "Formula 1 - All races" to "/f1-race-replays",
    "Formula 1 - 2026" to "/2026",
    "Formula 1 - 2025" to "/2025",
    "Formula 1 - 2024" to "/watch/formula_1/formula_1_2024/21",
    "Formula 1 - 2023" to "/f1-2023",
    "Formula 1 - 2022" to "/formula1-2022",
    "Formula 1 - 2021" to "/formula1-2021",
    "Formula 1 - 2020" to "/f1-2020",
    "Formula 1 - 2019" to "/f1-2019",
    "Formula 1 - Archive (2000-2018)" to "/f1-archive-races",
    "Formula 1 - Documentaries" to "/f1-documentaries",
    "Formula 2" to "/f2-full-races",
    "Formula 3" to "/f3-full-races",
    "Formula E" to "/formula-e",
    "F1 Academy" to "/f1-academy",
    "IndyCar" to "/indycar",
    "NASCAR" to "/nascar",
    "WRC" to "/wrc",
    "WSBK" to "/wsbk",
    "Other (MotoGP, ...)" to "/other",
)
