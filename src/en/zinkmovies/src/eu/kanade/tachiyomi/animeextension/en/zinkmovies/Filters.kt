package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores the category"),
    CategoryFilter(),
)

class CategoryFilter :
    AnimeFilter.Select<String>(
        "Category",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
    val slug get() = CATEGORIES[state].second
}

private val CATEGORIES = listOf(
    "None" to "",
    "Hollywood" to "hollywood",
    "Bollywood" to "bollywood",
    "South Indian" to "south",
    "Dual Audio" to "dual-audio",
    "Hindi Dubbed" to "hindi-dubbed",
    "Web Series" to "web",
    "Television" to "television",
    "Netflix" to "netflix",
    "Amazon Prime Video" to "amzn-prime-video",
    "Anime" to "anime",
    "Animation" to "animation",
    "K-Drama" to "k-drama",
    "4K Ultra HD" to "2160p-4k",
    "Action" to "action",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Drama" to "drama",
    "Horror" to "horror",
    "Mystery" to "mystery",
    "Romance" to "romance",
    "Sci-Fi" to "sifi",
    "Thriller" to "triller",
)
