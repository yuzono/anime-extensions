package eu.kanade.tachiyomi.animeextension.all.lunar

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {
    open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
        fun isDefault() = state == 0
    }

    class SortFilter :
        UriPartFilter(
            "Sort by",
            arrayOf(
                Pair("Popularity", "POPULARITY_DESC"),
                Pair("Trending", "TRENDING_DESC"),
                Pair("Average Score", "SCORE_DESC"),
                Pair("Release Date", "START_DATE_DESC"),
            ),
        )

    class YearFilter : AnimeFilter.Text("Year (e.g. 2024)", "")

    class GenreCheckBox(name: String, val id: String) : AnimeFilter.CheckBox(name, false)

    class GenreFilter :
        AnimeFilter.Group<AnimeFilter.CheckBox>(
            "Genres",
            GENRES.map { GenreCheckBox(it, it) },
        ) {
        fun getIncluded(): List<String> = state.filter { it.state }.map { (it as GenreCheckBox).id }
    }

    val GENRES = arrayOf(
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

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        YearFilter(),
        AnimeFilter.Separator(),
        GenreFilter(),
    )
}
