package eu.kanade.tachiyomi.animeextension.en.animex

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import java.util.Calendar

open class SelectFilter(name: String, private val options: List<Pair<String, String?>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
    val selected get() = value?.let(::listOf)
}

class CheckBoxOption(name: String, val value: String) : AnimeFilter.CheckBox(name)

class TriStateOption(name: String) : AnimeFilter.TriState(name)

class SortFilter : AnimeFilter.Sort("Sort by", SORTS.map { it.first }.toTypedArray(), Selection(0, false)) {
    fun toDto() = state?.let { SortDto(SORTS[it.index].second, if (it.ascending) "ASC" else "DESC") }
}

class StatusFilter :
    SelectFilter(
        "Status",
        listOf(
            "Any" to null,
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Not yet released" to "NOT_YET_RELEASED",
            "Cancelled" to "CANCELLED",
        ),
    )

class SeasonFilter :
    SelectFilter(
        "Season",
        listOf(
            "Any" to null,
            "Winter" to "WINTER",
            "Spring" to "SPRING",
            "Summer" to "SUMMER",
            "Fall" to "FALL",
        ),
    )

class YearFilter :
    SelectFilter(
        "Year",
        listOf("Any" to null) + (Calendar.getInstance().get(Calendar.YEAR) + 1 downTo 1940).map { "$it" to "$it" },
    )

class AudioFilter :
    SelectFilter(
        "Audio",
        listOf(
            "Any" to null,
            "Subbed" to "SUB",
            "Dubbed" to "DUB",
            "Subbed and dubbed" to "BOTH",
        ),
    )

class FormatFilter : AnimeFilter.Group<CheckBoxOption>("Format", FORMATS.map { (name, value) -> CheckBoxOption(name, value) }) {
    val checked get() = state.filter { it.state }.map { it.value }.ifEmpty { null }
}

class GenreFilter : AnimeFilter.Group<TriStateOption>("Genres", GENRES.map(::TriStateOption)) {
    val included get() = state.filter { it.isIncluded() }.map { it.name }.ifEmpty { null }
    val excluded get() = state.filter { it.isExcluded() }.map { it.name }.ifEmpty { null }
}

fun getFilters() = AnimeFilterList(
    SortFilter(),
    StatusFilter(),
    SeasonFilter(),
    YearFilter(),
    AudioFilter(),
    FormatFilter(),
    GenreFilter(),
)

private val SORTS = listOf(
    "Popularity" to "POPULARITY",
    "Trending" to "TRENDING",
    "Score" to "AVERAGE_SCORE",
    "Favourites" to "FAVOURITES",
    "Title" to "TITLE_ENGLISH",
    "Year" to "SEASON_YEAR",
    "Episodes" to "EPISODE_COUNT",
    "Date added" to "CREATED_AT",
)

private val FORMATS = listOf(
    "TV" to "TV",
    "TV Short" to "TV_SHORT",
    "Movie" to "MOVIE",
    "OVA" to "OVA",
    "ONA" to "ONA",
    "Special" to "SPECIAL",
    "Music" to "MUSIC",
)

private val GENRES = listOf(
    "Action",
    "Adventure",
    "Comedy",
    "Drama",
    "Ecchi",
    "Fantasy",
    "Horror",
    "Mahou Shoujo",
    "Mecha",
    "Music",
    "Mystery",
    "Psychological",
    "Romance",
    "Sci-Fi",
    "Slice of Life",
    "Sports",
    "Supernatural",
    "Thriller",
)
