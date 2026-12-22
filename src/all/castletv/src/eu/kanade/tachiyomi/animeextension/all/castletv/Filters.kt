package eu.kanade.tachiyomi.animeextension.all.castletv

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import java.util.Calendar
import java.util.TimeZone

open class SelectFilter<T>(name: String, private val options: List<Pair<String, T>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val selected get() = options[state].second
}

/** Tag ids of the search API. */
class GenreFilter :
    SelectFilter<String?>(
        "Genre",
        listOf(
            "Any" to null,
            "Action" to "1003",
            "Cartoon" to "1008",
            "Comedy" to "1006",
            "Crime" to "1011",
            "Documentary" to "1009",
            "Drama" to "1004",
            "Mystery" to "1002",
            "Romance" to "1007",
            "Science fiction" to "1001",
            "Thriller" to "1005",
        ),
    )

/** A whole section when [rowId] is null. */
class Category(val locationId: Int, val rowId: Long? = null)

class CategoryFilter(categories: List<Pair<String, Category>>) : SelectFilter<Category>("Category", categories)

class LanguageFilter :
    SelectFilter<String?>(
        "Audio",
        listOf("Any" to null) + LANGUAGES.map { it to it },
    )

class YearFilter :
    SelectFilter<IntRange?>(
        "Year",
        listOf("Any" to null) +
            (utcCalendar().get(Calendar.YEAR) downTo FIRST_YEAR).map { it.toString() to it..it } +
            listOf("Before $FIRST_YEAR" to (0 until FIRST_YEAR)),
    ) {
    companion object {
        private const val FIRST_YEAR = 2010
    }
}

class SortFilter :
    SelectFilter<Comparator<ContentDto>?>(
        "Sort by",
        listOf(
            "Castle TV's order" to null,
            "Newest" to compareByDescending<ContentDto> { it.publishTime },
            "Most watched" to compareByDescending<ContentDto> { it.heat },
            "Score" to compareByDescending<ContentDto> { it.score },
        ),
    )

fun ContentDto.isIn(years: IntRange): Boolean = utcCalendar().apply { timeInMillis = publishTime }.get(Calendar.YEAR) in years

private fun utcCalendar() = Calendar.getInstance(TimeZone.getTimeZone("UTC"))

val LANGUAGES = listOf(
    "Hindi",
    "English",
    "Tamil",
    "Telugu",
    "Malayalam",
    "Kannada",
    "Bengali",
    "Marathi",
    "Punjabi",
    "Japanese",
    "Korean",
    "Spanish",
    "French",
    "Portuguese",
)
