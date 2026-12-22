package eu.kanade.tachiyomi.animeextension.en.vegamovies

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull
import java.util.Calendar

open class UriPartFilter(
    displayName: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class CategoryFilter : UriPartFilter("Category", CATEGORIES)

class GenreFilter : UriPartFilter("Genre", GENRES)

class YearFilter : UriPartFilter("Year", years())

fun filterList() = AnimeFilterList(
    AnimeFilter.Header("Text search ignores filters, and only the first filter set applies"),
    CategoryFilter(),
    GenreFilter(),
    YearFilter(),
)

/** The listing path of the first filter that is set, or null when none is. */
fun AnimeFilterList.listingPath(): String? = sequenceOf(
    firstInstanceOrNull<CategoryFilter>(),
    firstInstanceOrNull<GenreFilter>(),
    firstInstanceOrNull<YearFilter>(),
).mapNotNull { it?.toUriPart() }.firstOrNull { it.isNotEmpty() }

private fun years(): Array<Pair<String, String>> {
    val current = Calendar.getInstance().get(Calendar.YEAR)
    return arrayOf("Any" to "") + (current downTo 2000).map { "$it" to "xfsearch/year/$it" }
}

private val CATEGORIES = arrayOf(
    "All" to "",
    "Bollywood" to "bollywood-movies",
    "Bollywood 1080p" to "bollywood-movies/1080p-bollywood-movies-dvdrip-brrip",
    "Bollywood 720p" to "bollywood-movies/720p-bollywood-movies-dvdrip-brrip",
    "Bollywood 300MB" to "bollywood-movies/bollywood-movies-300mb",
    "Bollywood HEVC 100MB" to "bollywood-movies/bollywood-hevc-movies-100mb-mkv",
    "Hollywood" to "hollywood-movies",
    "Hollywood 1080p" to "hollywood-movies/1080p-hollywood-movies-dvdrip-brrip",
    "Hollywood 720p" to "hollywood-movies/720p-hollywood-movies-dvdrip-brrip",
    "Hollywood 300MB" to "hollywood-movies/hollywood-300mb-movies",
    "Dual Audio" to "dual-audio-hindi-english-movies",
    "Dual Audio 1080p" to "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-mkv-1080p",
    "Dual Audio 720p" to "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-mkv-720p",
    "Dual Audio 300MB" to "dual-audio-hindi-english-movies/dual-audio-hindi-english-movies-300mb",
    "South Indian Dubbed" to "dual-audio-hindi-english-movies/south-indian-dubbed-movies-download",
    "Hindi Telugu" to "dual-audio-hindi-english-movies/dual-audio-hindi-telugu-movie",
    "Tamil" to "tamil-movies",
    "Telugu" to "telugu-movies-free-download",
    "TV Shows" to "tv-shows",
    "Web Series (Hindi)" to "tv-shows/web-series-hindi",
    "Hindi Dubbed TV Shows" to "tv-shows/hindi-dubbed-tv-shows",
    "Award Shows" to "tv-shows/awards-shows",
    "WWE" to "tv-shows/wwe-wrestling",
)

private val GENRES = arrayOf(
    "Any" to "",
    "Action" to "action",
    "Adventure" to "adventure",
    "Animation" to "animation",
    "Cartoon" to "cartoon",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Documentary" to "documentary",
    "Drama" to "drama",
    "Family" to "family",
    "Fantasy" to "fantasy",
    "History" to "history",
    "Horror" to "horror",
    "Mystery" to "mystery",
    "Romance" to "romance",
    "Thriller" to "thriller",
    "War" to "war",
)
